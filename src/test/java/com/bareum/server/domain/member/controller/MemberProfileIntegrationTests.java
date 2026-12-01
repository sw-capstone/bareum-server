package com.bareum.server.domain.member.controller;

import static org.junit.jupiter.api.Assertions.*;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.jdbc.core.JdbcTemplate;

import com.bareum.server.domain.auth.exception.AuthException;
import com.bareum.server.domain.auth.service.LoginJwtService;
import com.bareum.server.domain.member.entity.Member;
import com.bareum.server.domain.member.enums.SignupMethod;
import com.bareum.server.domain.member.repository.MemberRepository;
import com.bareum.server.domain.member.service.MemberProfileService;

import tools.jackson.databind.json.JsonMapper;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
	properties = "auth.login.allowed-origins=https://web.example.invalid")
class MemberProfileIntegrationTests {
	private static final String PATH = "/api/v1/members/me/name";
	private final List<Member> accounts = new ArrayList<>();
	private final HttpClient client = HttpClient.newHttpClient();
	@LocalServerPort
	private int port;
	@Autowired
	private MemberRepository members;
	@Autowired
	private MemberProfileService profiles;
	@Autowired
	private LoginJwtService jwt;
	@Autowired
	private JdbcTemplate jdbc;
	@Autowired
	private JsonMapper mapper;
	private Member local;

	@BeforeEach
	void setUp() {
		local = account(SignupMethod.LOCAL);
	}

	@AfterEach
	void cleanUp() {
		for (var account : accounts)
			members.deleteById(account.getId());
	}

	@ParameterizedTest
	@EnumSource(SignupMethod.class)
	void bothSignupMethodsCanChangeOnlyTheirOwnNameWithoutLoggingOut(SignupMethod method) throws Exception {
		var account = method == SignupMethod.LOCAL ? local : account(method);
		var other = account(SignupMethod.LOCAL);
		var before = jdbc.queryForMap("SELECT * FROM member WHERE id=?", account.getId());
		String access = access(account, Instant.now().plusSeconds(900));
		String name = "바름 사용자";
		var response = change(mapper.writeValueAsString(Map.of(
				"name", name, "memberId", other.getId(), "email", "replacement@example.invalid")), access);
		assertEquals(204, response.statusCode(), response.body());
		assertEquals("", response.body());
		assertEquals("no-store", response.headers().firstValue("Cache-Control").orElseThrow());
		assertTrue(response.headers().allValues("Set-Cookie").isEmpty());
		var after = jdbc.queryForMap("SELECT * FROM member WHERE id=?", account.getId());
		assertEquals(name, after.remove("name"));
		before.remove("name");
		before.remove("updated_at");
		after.remove("updated_at");
		assertEquals(before, after);
		assertEquals("기존 이름", members.findById(other.getId()).orElseThrow().getName());

		var me = request("GET", "/api/v1/auth/me", null, "Authorization", "Bearer " + access);
		assertEquals(200, me.statusCode(), me.body());
		var user = mapper.readTree(me.body());
		assertEquals(name, user.path("name").asString());
		assertEquals(account.getEmail(), user.path("email").asString());
		assertEquals(account.getId().longValue(), user.path("memberId").asLong());
	}

	@ParameterizedTest
	@ValueSource(strings = {"{}", "{\"name\":null}", "{\"name\":\"\"}", "{\"name\":\" \\t\\n\"}", "{", "null"})
	void invalidInputDoesNotChangeTheStoredName(String body) throws Exception {
		assertEquals(400, change(body, access(local, Instant.now().plusSeconds(900))).statusCode());
		assertEquals("기존 이름", members.findById(local.getId()).orElseThrow().getName());
	}

	@Test
	void rejectsNulInTheNameBeforePersistence() throws Exception {
		String name = "앞" + (char)0 + "뒤";
		var response = change(mapper.writeValueAsString(Map.of("name", name)),
				access(local, Instant.now().plusSeconds(900)));
		assertEquals(400, response.statusCode(), response.body());
		var problem = mapper.readTree(response.body());
		assertEquals("COMMON-0002", problem.path("code").asString());
		assertEquals("name", problem.path("errors").get(0).path("field").asString());
		assertEquals("기존 이름", members.findById(local.getId()).orElseThrow().getName());
	}

	@Test
	void usesTheSameLengthLimitAndPreservesInputAsSignup() throws Exception {
		String access = access(local, Instant.now().plusSeconds(900));
		String name = " " + "가".repeat(253) + " ";
		assertEquals(204, change(mapper.writeValueAsString(Map.of("name", name)), access).statusCode());
		assertEquals(name, members.findById(local.getId()).orElseThrow().getName());
		assertEquals(400, change(mapper.writeValueAsString(Map.of("name", "가".repeat(256))), access).statusCode());
		assertEquals(name, members.findById(local.getId()).orElseThrow().getName());
	}

	@Test
	void invalidOrExpiredAccessCannotChangeAName() throws Exception {
		for (String access : List.of("invalid", access(local, Instant.now().minusSeconds(60)))) {
			var response = change("{\"name\":\"다른 이름\"}", access);
			assertEquals(401, response.statusCode(), response.body());
			assertEquals("AUTH-0017", mapper.readTree(response.body()).path("code").asString());
		}
		assertEquals("기존 이름", members.findById(local.getId()).orElseThrow().getName());
	}

	@Test
	void refreshCookieAndCsrfAloneCannotAuthenticateTheUpdate() throws Exception {
		var csrf = request("GET", "/api/v1/auth/csrf", null);
		String cookie = csrf.headers().firstValue("Set-Cookie").orElseThrow().split(";", 2)[0];
		String refresh =
				jwt.issue("refresh", local.getId(), UUID.randomUUID(), Instant.now(), Instant.now().plusSeconds(900),
						local.getPasswordVersion());
		var response = request("PATCH", PATH, "{\"name\":\"다른 이름\"}",
				"Cookie", cookie + "; bareum_refresh=" + refresh,
				"X-CSRF-TOKEN", mapper.readTree(csrf.body()).path("token").asString());
		assertEquals(401, response.statusCode(), response.body());
		assertEquals("AUTH-0017", mapper.readTree(response.body()).path("code").asString());
		assertEquals("기존 이름", members.findById(local.getId()).orElseThrow().getName());
	}

	@Test
	void missingBearerAndCsrfTokensAreRejectedByCsrfFirst() throws Exception {
		var response = request("PATCH", PATH, "{\"name\":\"다른 이름\"}");
		assertEquals(403, response.statusCode(), response.body());
		assertEquals("AUTH-0018", mapper.readTree(response.body()).path("code").asString());
		assertEquals("기존 이름", members.findById(local.getId()).orElseThrow().getName());
	}

	@ParameterizedTest
	@ValueSource(strings = {"SUSPENDED", "DELETED"})
	void rechecksMemberStateBeforeWriting(String status) {
		jdbc.update("UPDATE member SET status=? WHERE id=?", status, local.getId());
		var failure = assertThrows(AuthException.class, () -> profiles.changeName(local.getId(), "다른 이름"));
		assertEquals("AUTH-0017", failure.getBaseErrorCode().getCode());
		assertEquals("기존 이름", members.findById(local.getId()).orElseThrow().getName());
	}

	@Test
	void rejectsAMemberWithAWithdrawalMarkerEvenIfStatusIsActive() {
		jdbc.update("UPDATE member SET withdrawn_at=now() WHERE id=?", local.getId());
		assertThrows(AuthException.class, () -> profiles.changeName(local.getId(), "다른 이름"));
		assertEquals("기존 이름", members.findById(local.getId()).orElseThrow().getName());
	}

	@Test
	void missingMemberCannotBeUpdated() {
		members.deleteById(local.getId());
		assertThrows(AuthException.class, () -> profiles.changeName(local.getId(), "다른 이름"));
	}

	@Test
	void configuredFrontendCanSendAnAuthenticatedPatch() throws Exception {
		var response = request("OPTIONS", PATH, null, "Origin", "https://web.example.invalid",
				"Access-Control-Request-Method", "PATCH", "Access-Control-Request-Headers",
				"authorization,content-type");
		assertEquals(200, response.statusCode(), response.body());
		assertEquals("https://web.example.invalid",
				response.headers().firstValue("Access-Control-Allow-Origin").orElseThrow());
	}

	@Test
	void publishesTheRequestAndAuthenticationContract() throws Exception {
		var response = request("GET", "/v3/api-docs", null);
		assertEquals(200, response.statusCode(), response.body());
		var document = mapper.readTree(response.body());
		var operation = document.path("paths").path(PATH).path("patch");
		assertTrue(operation.path("security").get(0).has("bearerAuth"));
		assertTrue(operation.path("requestBody").path("required").asBoolean());
		assertTrue(operation.path("responses").has("204"));
		assertFalse(operation.path("responses").path("204").has("content"));
		var schema = document.at("/components/schemas/MemberNameUpdateRequest");
		assertEquals("name", schema.path("required").get(0).asString());
		assertEquals(255, schema.at("/properties/name/maxLength").asInt());
		assertEquals("[^\\x00]*", schema.at("/properties/name/pattern").asString());
	}

	private Member account(SignupMethod method) {
		String email = "name-update-" + UUID.randomUUID() + "@example.invalid";
		var member = method == SignupMethod.GOOGLE ? Member.createGoogle(email, "기존 이름")
				: Member.createLocal(email, "기존 이름", "fixture-password-hash");
		member = members.saveAndFlush(member);
		accounts.add(member);
		return member;
	}

	private String access(Member member, Instant expiresAt) {
		return jwt.issue("access", member.getId(), UUID.randomUUID(), expiresAt.minusSeconds(900), expiresAt,
				member.getPasswordVersion());
	}

	private HttpResponse<String> change(String body, String access) throws Exception {
		return request("PATCH", PATH, body, "Authorization", "Bearer " + access);
	}

	private HttpResponse<String> request(String method, String path, String body, String... headers) throws Exception {
		var builder = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path));
		for (int i = 0; i < headers.length; i += 2)
			builder.header(headers[i], headers[i + 1]);
		if (body != null)
			builder.header("Content-Type", "application/json");
		builder.method(method,
				body == null ? HttpRequest.BodyPublishers.noBody() : HttpRequest.BodyPublishers.ofString(body));
		return client.send(builder.build(), HttpResponse.BodyHandlers.ofString());
	}
}
