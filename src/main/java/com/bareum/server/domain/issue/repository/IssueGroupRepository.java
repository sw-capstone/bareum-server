package com.bareum.server.domain.issue.repository;

import java.util.List;
import java.util.Optional;
import java.util.Set;

import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.Repository;

import com.bareum.server.domain.analysis.enums.AnalysisAreaCode;
import com.bareum.server.domain.issue.entity.Issue;
import com.bareum.server.domain.issue.entity.IssueEvidence;
import com.bareum.server.domain.issue.entity.IssueGroup;
import com.bareum.server.domain.issue.entity.IssueSuggestion;

public interface IssueGroupRepository extends Repository<IssueGroup, Long> {
	IssueGroup save(IssueGroup group);

	List<IssueGroup> findByReportAnalysisIdAndSourceIndexIsNotNull(long analysisId);

	@Query("""
			select g from IssueGroup g join fetch g.reportAnalysis a join a.content c join c.report r
			where g.id = :groupId and r.member.id = :memberId and a.deletedAt is null
			  and r.deletedAt is null and r.intakeCancelledAt is null
			""")
	Optional<IssueGroup> findOwnedGroup(long memberId, long groupId);

	@Query("""
			select i from Issue i join fetch i.analysisAreaResult a
			where i.issueGroup.id in :groupIds and a.areaCode in :areas order by i.id
			""")
	List<Issue> findIssues(List<Long> groupIds, Set<AnalysisAreaCode> areas);

	@Query("""
			select e from IssueEvidence e join e.issue i
			where i.issueGroup.id in :groupIds and i.analysisAreaResult.areaCode in :areas order by i.id, e.id
			""")
	List<IssueEvidence> findEvidence(List<Long> groupIds, Set<AnalysisAreaCode> areas);

	@Query("select s from IssueSuggestion s where s.issueGroup.id in :groupIds")
	List<IssueSuggestion> findSuggestions(List<Long> groupIds);
}
