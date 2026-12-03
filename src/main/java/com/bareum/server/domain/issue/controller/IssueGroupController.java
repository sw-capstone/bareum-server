package com.bareum.server.domain.issue.controller;

import org.springframework.web.bind.annotation.RestController;

import com.bareum.server.domain.issue.dto.IssueGroupDetailResponse;
import com.bareum.server.domain.issue.service.IssueGroupService;
import com.bareum.server.global.security.LoginPrincipal;

import lombok.RequiredArgsConstructor;

@RestController
@RequiredArgsConstructor
public class IssueGroupController implements IssueGroupControllerDocs {
	private final IssueGroupService groups;

	@Override
	public IssueGroupDetailResponse getDetail(long groupId, LoginPrincipal principal) {
		return groups.getDetail(principal.memberId(), groupId);
	}
}
