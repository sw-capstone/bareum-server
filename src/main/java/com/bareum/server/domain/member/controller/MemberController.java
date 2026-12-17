package com.bareum.server.domain.member.controller;

import java.net.URI;

import org.springframework.http.CacheControl;
import org.springframework.http.HttpHeaders;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import com.bareum.server.domain.auth.dto.response.EmailVerificationConfirmResponse;
import com.bareum.server.domain.auth.dto.response.EmailVerificationDeliveryResponse;
import com.bareum.server.domain.auth.service.LoginCookieFactory;
import com.bareum.server.domain.member.dto.request.MemberNameUpdateRequest;
import com.bareum.server.domain.member.dto.request.MemberWithdrawalRequest;
import com.bareum.server.domain.member.dto.request.WithdrawalCodeRequest;
import com.bareum.server.domain.member.dto.response.GoogleWithdrawalNonceResponse;
import com.bareum.server.domain.member.service.MemberProfileService;
import com.bareum.server.domain.member.service.MemberWithdrawalService;
import com.bareum.server.domain.member.service.MemberWithdrawalVerificationService;
import com.bareum.server.global.security.LoginPrincipal;

import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;

@RestController
@RequiredArgsConstructor
@RequestMapping("/api/v1/members")
public class MemberController implements MemberControllerDocs {
	private final MemberProfileService profiles;
	private final MemberWithdrawalService withdrawals;
	private final MemberWithdrawalVerificationService withdrawalVerification;
	private final LoginCookieFactory cookies;

	@PatchMapping(value = "/me/name", consumes = "application/json")
	public ResponseEntity<Void> changeName(
		@AuthenticationPrincipal LoginPrincipal principal,
		@Valid @RequestBody MemberNameUpdateRequest request
	) {
		profiles.changeName(principal.memberId(), request.name());
		return ResponseEntity.noContent().cacheControl(CacheControl.noStore()).build();
	}

	@PostMapping("/me/withdrawal/email-verification")
	public ResponseEntity<EmailVerificationDeliveryResponse> sendWithdrawalCode(
		@AuthenticationPrincipal LoginPrincipal principal
	) {
		return withdrawalDelivery(withdrawalVerification.send(principal.memberId()));
	}

	@PostMapping("/me/withdrawal/email-verification/resend")
	public ResponseEntity<EmailVerificationDeliveryResponse> resendWithdrawalCode(
		@AuthenticationPrincipal LoginPrincipal principal
	) {
		return withdrawalDelivery(withdrawalVerification.resend(principal.memberId()));
	}

	@PostMapping(value = "/me/withdrawal/email-verification/code", consumes = "application/json")
	public ResponseEntity<EmailVerificationConfirmResponse> confirmWithdrawalCode(
		@AuthenticationPrincipal LoginPrincipal principal,
		@Valid @RequestBody WithdrawalCodeRequest request
	) {
		return ResponseEntity.ok()
				.cacheControl(CacheControl.noStore())
				.body(withdrawalVerification.confirm(principal.memberId(), request.code()));
	}

	@PostMapping("/me/withdrawal/google-nonce")
	public ResponseEntity<GoogleWithdrawalNonceResponse>
			issueGoogleNonce(@AuthenticationPrincipal LoginPrincipal principal) {
		return ResponseEntity.ok()
				.cacheControl(CacheControl.noStore())
				.body(withdrawalVerification.issueGoogleNonce(principal.memberId()));
	}

	@DeleteMapping(value = "/me", consumes = "application/json")
	public ResponseEntity<Void> withdraw(
		@AuthenticationPrincipal LoginPrincipal principal,
		@Valid @RequestBody MemberWithdrawalRequest request
	) {
		withdrawals.withdraw(principal.memberId(), request);
		return ResponseEntity.noContent()
				.cacheControl(CacheControl.noStore())
				.header("Pragma", "no-cache")
				.header(HttpHeaders.SET_COOKIE, cookies.expireRefreshCookie(), cookies.expireCsrfCookie())
				.build();
	}

	private ResponseEntity<EmailVerificationDeliveryResponse> withdrawalDelivery(
		EmailVerificationDeliveryResponse response
	) {
		return ResponseEntity.accepted()
				.location(URI.create("/api/v1/auth/email-verification/deliveries/" + response.requestId()))
				.cacheControl(CacheControl.noStore())
				.body(response);
	}
}
