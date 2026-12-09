package com.bareum.server.domain.analysis.repository;

import java.util.List;
import java.util.Optional;

import org.springframework.data.domain.Pageable;
import org.springframework.data.domain.Slice;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.Repository;

import com.bareum.server.domain.analysis.dto.response.ResultReportListResponse.ResultReportItem;
import com.bareum.server.domain.analysis.entity.AnalysisResultReport;

public interface AnalysisResultReportRepository extends Repository<AnalysisResultReport, Long> {
	AnalysisResultReport save(AnalysisResultReport report);

	String VISIBLE_TO_MEMBER = """
			where upload.member.id = :memberId and upload.deletedAt is null and a.deletedAt is null
				and a.status = com.bareum.server.domain.analysis.enums.AnalysisStatus.SUCCEEDED
			""";
	String NEWEST_FIRST = " order by result.generatedAt desc, result.id desc";
	String VISIBLE_REPORTS = """
			select result from AnalysisResultReport result
			join fetch result.reportAnalysis a
			join a.content c join c.report upload
			""" + VISIBLE_TO_MEMBER;

	String VISIBLE_ITEMS = """
			from AnalysisResultReport result join result.reportAnalysis a
			join a.content c join c.report upload
			join ReportFile f on f.report = upload
			""" + VISIBLE_TO_MEMBER + """
				and f.role = com.bareum.server.domain.report.enums.ReportFileRole.ORIGINAL
				and locate(lower(:keyword), lower(f.filename)) > 0
			""";

	@Query("select count(result) " + VISIBLE_ITEMS)
	long countVisibleItems(long memberId, String keyword);

	@Query("select result.id, upload.id, a.id, f.filename, result.generatedAt " + VISIBLE_ITEMS + NEWEST_FIRST)
	List<ResultReportItem> findVisibleItems(long memberId, String keyword, Pageable pageable);

	@Query(VISIBLE_REPORTS + NEWEST_FIRST)
	Slice<AnalysisResultReport> findVisibleByMemberId(long memberId, Pageable pageable);

	@Query(VISIBLE_REPORTS + " and a.id = :analysisId")
	Optional<AnalysisResultReport> findVisibleByAnalysisId(long memberId, long analysisId);
}
