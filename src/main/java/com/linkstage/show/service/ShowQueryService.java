package com.linkstage.show.service;

import java.time.LocalDateTime;
import java.util.List;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.linkstage.show.dto.ShowResponse;
import com.linkstage.show.entity.ShowStatus;
import com.linkstage.show.repository.ShowRepository;

import lombok.RequiredArgsConstructor;

@Service
@RequiredArgsConstructor
@Transactional(readOnly = true)
public class ShowQueryService {

	private final ShowRepository showRepository;

	// 판매 중인 공연과 그 회차 목록
	public List<ShowResponse> findOnSaleShows() {
		LocalDateTime now = LocalDateTime.now();
		return showRepository.findAllWithSchedules(ShowStatus.ON_SALE)
			.stream()
			.map(show -> ShowResponse.from(show, now))
			.toList();
	}

}
