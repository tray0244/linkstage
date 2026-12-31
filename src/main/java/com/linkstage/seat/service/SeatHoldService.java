package com.linkstage.seat.service;

import java.time.LocalDateTime;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;

import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Service;

import com.linkstage.common.config.QueueProperties;
import com.linkstage.common.exception.BusinessException;
import com.linkstage.common.exception.ErrorCode;
import com.linkstage.common.exception.ErrorMessage;
import com.linkstage.queue.repository.QueueStore;
import com.linkstage.seat.dto.HoldRequest;
import com.linkstage.seat.dto.HoldResponse;
import com.linkstage.seat.entity.HoldGroup;
import com.linkstage.seat.entity.HoldGroupStatus;
import com.linkstage.seat.repository.HoldGroupRepository;
import com.linkstage.seat.repository.SeatHoldStore;
import com.linkstage.show.entity.Schedule;
import com.linkstage.show.entity.ScheduleSeat;
import com.linkstage.show.repository.ScheduleRepository;
import com.linkstage.show.repository.ScheduleSeatRepository;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

// 좌석 잡기·풀기. Redis Lua로 먼저 판정하고, 성공했을 때만 DB에 기록한다.
// 이 클래스에는 트랜잭션을 걸지 않는다. DB 저장은 HoldRecorder가 한다.
@Slf4j
@Service
@RequiredArgsConstructor
public class SeatHoldService {

	private final ScheduleRepository scheduleRepository;

	private final ScheduleSeatRepository scheduleSeatRepository;

	private final HoldGroupRepository holdGroupRepository;

	private final SeatHoldStore seatHoldStore;

	private final QueueStore queueStore;

	private final QueueProperties queueProperties;

	private final HoldRecorder holdRecorder;

	public HoldResponse hold(Long memberId, Long scheduleId, HoldRequest request) {
		String requestId = request.requestId();
		List<Long> seatIds = request.seatIds().stream().sorted().toList();
		if (new HashSet<>(seatIds).size() != seatIds.size()) {
			throw new BusinessException(ErrorCode.INVALID_REQUEST, ErrorMessage.SEAT_DUPLICATED);
		}
		Schedule schedule = scheduleRepository.findWithShow(scheduleId)
			.orElseThrow(() -> new BusinessException(ErrorCode.NOT_FOUND, ErrorMessage.SCHEDULE_NOT_FOUND + scheduleId));
		if (seatIds.size() > schedule.getShow().getMaxTicketsPerOrder()) {
			throw new BusinessException(ErrorCode.TOO_MANY_SEATS);
		}

		// 같은 requestId를 이미 처리했으면 그 결과를 그대로 돌려준다 (멱등). 회차나 좌석이 다르면 400이다.
		// 아래 판매 상태 검사보다 먼저 한다. 처리한 뒤에 판매가 끝났어도 처음 결과를 준다.
		Optional<HoldGroup> existing = holdGroupRepository.findWithSeatHolds(requestId);
		if (existing.isPresent()) {
			HoldGroup first = existing.get();
			checkSameRequest(memberId, scheduleId, seatIds, first);
			return toResponse(first);
		}

		// 대기열 스위치와 관계없이 언제나 검사한다. 위에서 읽은 회차를 쓴다.
		if (!schedule.isOnSale()) {
			throw new BusinessException(ErrorCode.NOT_ON_SALE, ErrorMessage.SCHEDULE_NOT_ON_SALE + scheduleId);
		}
		// 종료 전에 잡은 좌석은 종료 뒤에도 결제할 수 있다. 결제는 종료 시각을 보지 않는다.
		if (schedule.isSalesClosed(LocalDateTime.now())) {
			throw new BusinessException(ErrorCode.SALES_CLOSED);
		}

		// 대기열이 켜져 있으면 입장 명단에 있고 만료되지 않은 회원만 받는다. 입장 토큰 없이 명단을 직접 본다.
		// 이 확인과 hold.lua 사이의 몇 밀리초 틈은 받아들인다.
		if (queueProperties.enabled() && !queueStore.isAdmitted(scheduleId, memberId, System.currentTimeMillis())) {
			throw new BusinessException(ErrorCode.ENTRY_REQUIRED);
		}

		List<ScheduleSeat> scheduleSeats = scheduleSeatRepository.findAllBySeatIds(scheduleId, seatIds);
		if (scheduleSeats.size() != seatIds.size()) {
			throw new BusinessException(ErrorCode.INVALID_REQUEST, ErrorMessage.SEAT_NOT_IN_SCHEDULE);
		}

		if (!seatHoldStore.hold(scheduleId, seatIds, requestId)) {
			throw new BusinessException(ErrorCode.SEAT_UNAVAILABLE);
		}

		LocalDateTime expiresAt = LocalDateTime.now().plus(SeatHoldStore.HOLD_TTL);
		List<Long> scheduleSeatIds = scheduleSeats.stream().map(ScheduleSeat::getId).toList();
		try {
			holdRecorder.save(HoldGroup.hold(requestId, memberId, scheduleId, scheduleSeatIds, expiresAt));
		}
		catch (DataIntegrityViolationException e) {
			// 같은 requestId가 동시에 두 번 와서 다른 쪽이 먼저 저장했다.
			Optional<HoldGroup> saved = holdGroupRepository.findWithSeatHolds(requestId);
			if (saved.isEmpty()) {
				rollback(scheduleId, seatIds, requestId);
				throw e;
			}
			HoldGroup first = saved.get();
			// 내용이 같으면 좌석은 먼저 저장한 요청의 것이므로 풀지 않는다.
			if (sameContent(first, scheduleId, seatIds)) {
				checkOwner(memberId, first);
				return toResponse(first);
			}
			rollback(scheduleId, seatsToRelease(first, scheduleId, seatIds), requestId);
			checkOwner(memberId, first);
			throw new BusinessException(ErrorCode.INVALID_REQUEST, ErrorMessage.REQUEST_CONTENT_MISMATCH);
		}
		catch (RuntimeException e) {
			rollback(scheduleId, seatIds, requestId);
			throw e;
		}
		extendAdmission(scheduleId, memberId);
		return new HoldResponse(requestId, seatIds, expiresAt);
	}

	// 좌석을 잡으면 입장 유지 시간을 선점 시간(10분)만큼 늘린다. 결제하는 동안 명단에서 빠지지 않게 하려는 것이다.
	// DB 저장까지 성공한 뒤에만 부른다. 늘리기가 실패해도 좌석은 이미 잡혔으므로 로그만 남긴다.
	private void extendAdmission(Long scheduleId, Long memberId) {
		if (!queueProperties.enabled()) {
			return;
		}
		try {
			queueStore.extendAdmission(scheduleId, memberId, System.currentTimeMillis() + SeatHoldStore.HOLD_TTL.toMillis());
		}
		catch (RuntimeException e) {
			log.warn("입장 유지 시간 늘리기 실패: 회차 {}, 회원 {}", scheduleId, memberId, e);
		}
	}

	public void release(Long memberId, String requestId) {
		HoldGroup group = findMine(memberId, requestId);
		// 이미 풀렸거나 만료로 적힌 선점은 그대로 둔다. EXPIRED를 RELEASED로 덮지 않는다.
		if (group.getStatus() != HoldGroupStatus.HOLDING) {
			checkReleasable(group.getStatus());
			return;
		}
		// release.lua가 지운 좌석 수로 판단한다. 0개면 Redis에서 이미 만료된 선점이다.
		// 확인(MGET)과 해제를 따로 하면 그 사이에 키가 만료될 수 있어서, 해제 결과를 그대로 쓴다.
		int released = seatHoldStore.release(group.getScheduleId(), seatIds(group), requestId);
		boolean marked = released == 0 ? holdRecorder.markExpired(group.getId())
				: holdRecorder.markReleased(group.getId());
		if (!marked) {
			// 그 사이에 다른 요청이 상태를 먼저 바꿨다. 다시 읽어서 실제 상태로 답한다.
			checkReleasable(currentStatus(group));
		}
	}

	// 결제가 끝난 선점만 막는다. RELEASED·EXPIRED는 204로 끝낸다.
	private void checkReleasable(HoldGroupStatus status) {
		if (status == HoldGroupStatus.CONFIRMED) {
			throw new BusinessException(ErrorCode.INVALID_REQUEST, ErrorMessage.PAID_HOLD_NOT_RELEASABLE);
		}
	}

	// 결제할 수 있는 내 선점을 돌려준다. 결제 준비가 부른다.
	// 선점이 살아 있는지는 Redis로 판단한다. 좌석 키가 모두 "HELD:이 requestId"여야 한다.
	// Redis에서 이미 만료됐거나 다른 요청이 잡았으면 EXPIRED로 적고 409를 준다.
	public HoldGroup getLiveHold(Long memberId, String requestId) {
		HoldGroup group = findMine(memberId, requestId);
		HoldLocker.throwIfNotHolding(group.getStatus());
		if (!seatHoldStore.isHeldBy(group.getScheduleId(), seatIds(group), requestId)) {
			expire(group);
		}
		return group;
	}

	// 결제 승인이 부른다. getLiveHold와 같지만, 좌석이 이 requestId로 확정(RESERVED)된 것도 살아 있다고 본다.
	// 같은 승인이 두 번 와서 먼저 온 요청이 confirm.lua를 끝냈으면 RESERVED다. 만료로 적으면 먼저 온 요청의 확정이 실패한다.
	public HoldGroup getConfirmableHold(Long memberId, Long holdGroupId) {
		HoldGroup group = holdGroupRepository.findWithSeatHoldsById(holdGroupId)
			.filter(g -> g.getMemberId().equals(memberId))
			.orElseThrow(() -> new BusinessException(ErrorCode.NOT_FOUND, ErrorMessage.HOLD_NOT_FOUND));
		HoldLocker.throwIfNotHolding(group.getStatus());
		if (!seatHoldStore.isHeldOrReservedBy(group.getScheduleId(), seatIds(group), group.getRequestId())) {
			expire(group);
		}
		return group;
	}

	// 선점의 좌석을 Redis에서 확정(RESERVED)으로 바꾼다. 하나라도 이 선점이 아니면 아무것도 바꾸지 않고 false다.
	public boolean confirmSeats(HoldGroup group) {
		return seatHoldStore.confirm(group.getScheduleId(), seatIds(group), group.getRequestId());
	}

	// confirmSeats가 확정한 좌석을 Redis에서 지운다. 결제 승인을 되돌릴 때 부른다.
	// 선점 기록은 HOLDING으로 둔다. 다음에 결제 준비, 좌석 풀기, 대사 배치 중 하나가 만료로 적는다.
	public void unconfirmSeats(HoldGroup group) {
		seatHoldStore.unconfirm(group.getScheduleId(), seatIds(group), group.getRequestId());
	}

	// 예매로 이어지지 않은 선점을 끝낸다. EXPIRED로 적고, 확정(RESERVED)된 좌석이 Redis에 남아 있으면 지운다. 대사 배치가 부른다.
	// 그 사이에 결제 승인이 예매를 확정했으면(CONFIRMED) 아무것도 바꾸지 않고 false다. 이때 RESERVED를 지우면 팔린 좌석을 또 잡을 수 있다.
	public boolean expireUnreserved(Long holdGroupId) {
		HoldGroup group = holdGroupRepository.findWithSeatHoldsById(holdGroupId)
			.orElseThrow(() -> new BusinessException(ErrorCode.NOT_FOUND, ErrorMessage.HOLD_NOT_FOUND));
		if (!holdRecorder.markExpired(holdGroupId) && statusOf(holdGroupId) == HoldGroupStatus.CONFIRMED) {
			return false;
		}
		unconfirmSeats(group);
		return true;
	}

	// 커밋된 최신 상태를 읽는다.
	public HoldGroupStatus statusOf(Long holdGroupId) {
		return holdGroupRepository.findById(holdGroupId)
			.map(HoldGroup::getStatus)
			.orElseThrow(() -> new BusinessException(ErrorCode.NOT_FOUND, ErrorMessage.HOLD_NOT_FOUND));
	}

	// Redis에서 끝난 선점을 EXPIRED로 적고 409를 준다.
	private void expire(HoldGroup group) {
		if (!holdRecorder.markExpired(group.getId())) {
			// 그 사이에 좌석 풀기나 결제 승인이 상태를 먼저 바꿨다. 그 상태로 답한다.
			HoldLocker.throwIfNotHolding(currentStatus(group));
		}
		throw new BusinessException(ErrorCode.HOLD_EXPIRED);
	}

	// 이 클래스에는 트랜잭션이 없으므로 커밋된 최신 상태를 읽는다.
	private HoldGroupStatus currentStatus(HoldGroup group) {
		return statusOf(group.getId());
	}

	// 남의 선점이면 없는 것과 같게 404를 준다. 있는지 없는지도 알려 주지 않는다.
	private HoldGroup findMine(Long memberId, String requestId) {
		return holdGroupRepository.findWithSeatHolds(requestId)
			.filter(g -> g.getMemberId().equals(memberId))
			.orElseThrow(() -> new BusinessException(ErrorCode.NOT_FOUND, ErrorMessage.HOLD_NOT_FOUND));
	}

	// DB 저장에 실패했을 때 Redis 선점을 되돌린다.
	// 멱등키를 먼저 지운다. 좌석을 먼저 풀면, 두 명령 사이에 온 같은 requestId 재시도가
	// 남은 멱등키 'OK'를 받아 좌석 없이 성공 처리될 수 있다.
	// 멱등키를 먼저 지우면 그 재시도는 아직 잡혀 있는 좌석을 보고 실패(409)한다.
	private void rollback(Long scheduleId, List<Long> seatIds, String requestId) {
		seatHoldStore.deleteHoldRequest(scheduleId, requestId);
		seatHoldStore.release(scheduleId, seatIds, requestId);
	}

	// 회원을 먼저 본다. 다른 회원의 requestId면 그 요청의 내용을 알려 주지 않는다.
	private void checkSameRequest(Long memberId, Long scheduleId, List<Long> seatIds, HoldGroup first) {
		checkOwner(memberId, first);
		if (!sameContent(first, scheduleId, seatIds)) {
			throw new BusinessException(ErrorCode.INVALID_REQUEST, ErrorMessage.REQUEST_CONTENT_MISMATCH);
		}
	}

	private void checkOwner(Long memberId, HoldGroup first) {
		if (!first.getMemberId().equals(memberId)) {
			throw new BusinessException(ErrorCode.INVALID_REQUEST, ErrorMessage.REQUEST_ID_USED);
		}
	}

	// 저장 충돌에서 내용이 다를 때 이 요청이 풀 좌석.
	// 같은 회차면 두 요청의 requestId가 같아 release.lua로는 주인을 가릴 수 없으므로, 먼저 저장된 기록의 좌석은 뺀다.
	// hold.lua에서 좌석을 비교하게 되면 좌석 빼기를 다시 본다.
	private List<Long> seatsToRelease(HoldGroup first, Long scheduleId, List<Long> seatIds) {
		if (!first.getScheduleId().equals(scheduleId)) {
			return seatIds;
		}
		List<Long> firstSeats = seatIds(first);
		return seatIds.stream().filter(id -> !firstSeats.contains(id)).toList();
	}

	// seatIds는 작은 번호부터 정렬된 목록이어야 한다.
	private boolean sameContent(HoldGroup first, Long scheduleId, List<Long> seatIds) {
		return first.getScheduleId().equals(scheduleId) && seatIds(first).equals(seatIds);
	}

	private HoldResponse toResponse(HoldGroup group) {
		return new HoldResponse(group.getRequestId(), seatIds(group), group.getExpiresAt());
	}

	// seat_hold에는 schedule_seat id만 있다. Redis 키와 응답에는 좌석 id가 필요하다. 작은 번호부터 준다.
	private List<Long> seatIds(HoldGroup group) {
		return scheduleSeatRepository.findAllWithSeatByIds(group.scheduleSeatIds())
			.stream()
			.map(ss -> ss.getSeat().getId())
			.sorted()
			.toList();
	}

}
