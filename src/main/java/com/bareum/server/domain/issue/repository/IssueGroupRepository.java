package com.bareum.server.domain.issue.repository;

import java.util.List;

import org.springframework.data.repository.Repository;

import com.bareum.server.domain.issue.entity.IssueGroup;

public interface IssueGroupRepository extends Repository<IssueGroup, Long> {
	IssueGroup save(IssueGroup group);

	List<IssueGroup> findByReportAnalysisIdAndSourceIndexIsNotNull(long analysisId);
}
