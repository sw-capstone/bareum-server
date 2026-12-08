package com.bareum.server.domain.report.repository;

import java.util.Optional;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;

import com.bareum.server.domain.report.entity.ReportContent;

/** 보고서의 공통 본문을 조회하고 저장한다. */
public interface ReportContentRepository extends JpaRepository<ReportContent, Long> {
	@Query(value = """
			select cast(c.content as text) from report_content c join report r on r.id = c.report_id
			where c.id = :contentId and r.deleted_at is null
			""", nativeQuery = true)
	Optional<String> findBodyJson(long contentId);
}
