package com.bareum.server.domain.report.repository;

import java.util.Collection;
import java.util.Optional;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;

import com.bareum.server.domain.report.entity.ReportContent;
import com.bareum.server.domain.report.entity.ReportParseAttempt;
import com.bareum.server.domain.report.enums.ParseStatus;

/** 파싱 이력을 저장하고 보고서에 진행 중인 파싱이 있는지 확인한다. */
public interface ReportParseAttemptRepository extends JpaRepository<ReportParseAttempt, Long> {
	@Query("""
			select c from ReportParseAttempt a join a.producedContent c
			where c.id = :contentId and a.processStatus = SUCCEEDED
			""")
	Optional<ReportContent> findSuccessfullyParsedContent(long contentId);

	long countByReportId(Long reportId);
	boolean existsByReportIdAndProcessStatusIn(Long reportId, Collection<ParseStatus> statuses);
}
