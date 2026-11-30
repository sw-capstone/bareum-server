package com.bareum.server.domain.member.controller;

import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import com.bareum.server.domain.member.dto.request.MemberNameUpdateRequest;
import com.bareum.server.domain.member.service.MemberProfileService;
import com.bareum.server.global.security.LoginPrincipal;

import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;

@RestController
@RequiredArgsConstructor
@RequestMapping("/api/v1/members")
public class MemberController implements MemberControllerDocs {
	private final MemberProfileService profiles;

	@PatchMapping(value = "/me/name", consumes = "application/json")
	public ResponseEntity<Void> changeName(
		@AuthenticationPrincipal LoginPrincipal principal,
		@Valid @RequestBody MemberNameUpdateRequest request
	) {
		profiles.changeName(principal.memberId(), request.name());
		return ResponseEntity.noContent().cacheControl(CacheControl.noStore()).build();
	}
}
