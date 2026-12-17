package com.bareum.server.domain.member.repository;

import java.time.Instant;

import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import jakarta.persistence.EntityManager;
import lombok.RequiredArgsConstructor;

/** 회원 ID에 고정된 일괄 파기. 이메일 기준 정리는 탈퇴 트랜잭션 안에서만 수행한다. */
@Repository
@RequiredArgsConstructor
@Transactional(propagation = Propagation.MANDATORY)
public class MemberWithdrawalDataRepository {
	private final EntityManager em;

	public void lockDocuments(long memberId) {
		em.createNativeQuery("select id from report_intake_request where member_id=:id order by id for update")
				.setParameter("id", memberId)
				.getResultList();
		em.createNativeQuery("select id from report where member_id=:id order by id for update")
				.setParameter("id", memberId)
				.getResultList();
		em.createNativeQuery("""
				select a.id from report_analysis a join report_content c on c.id=a.content_id
				join report r on r.id=c.report_id where r.member_id=:id order by a.id for update of a
				""").setParameter("id", memberId).getResultList();
	}

	public boolean hasUnfinishedWork(long memberId) {
		return (Boolean)em.createNativeQuery("""
				select exists(select 1 from report_intake_request where member_id=:id and status='PROCESSING')
				or exists(select 1 from report_parse_attempt p join report r on r.id=p.report_id
				    where r.member_id=:id and p.process_status in ('PENDING','PROCESSING'))
				or exists(select 1 from report_analysis a join report_content c on c.id=a.content_id
				    join report r on r.id=c.report_id where r.member_id=:id
				    and (a.status in ('PENDING','PROCESSING') or exists(
				        select 1 from report_analysis_step s where s.report_analysis_id=a.id
				        and s.step_code='REPORT_GENERATION' and s.status='PROCESSING')))
				""").setParameter("id", memberId).getSingleResult();
	}

	public void eraseAuthentication(long memberId, String email, String googleSubject) {
		em.flush();
		em.createQuery("delete from EmailVerificationSendLog l where upper(l.email)=upper(:email)")
				.setParameter("email", email)
				.executeUpdate();
		em.createQuery("delete from EmailOutbox o where upper(o.email)=upper(:email)")
				.setParameter("email", email)
				.executeUpdate();
		em.createQuery("delete from EmailVerification v where upper(v.email)=upper(:email)")
				.setParameter("email", email)
				.executeUpdate();
		if (googleSubject != null)
			em.createNativeQuery("delete from google_signup_proof where google_subject=:subject")
					.setParameter("subject", googleSubject)
					.executeUpdate();
		em.createQuery("delete from MemberAuth a where a.member.id=:id").setParameter("id", memberId).executeUpdate();
		em.createQuery("delete from MemberTerm t where t.member.id=:id").setParameter("id", memberId).executeUpdate();
		// Refresh 하위 소비 이력과 갱신 제한은 기존 FK의 ON DELETE CASCADE로 함께 파기한다.
		em.createNativeQuery("delete from refresh_token where member_id=:id")
				.setParameter("id", memberId)
				.executeUpdate();
		em.createNativeQuery("delete from revoked_login_session where member_id=:id")
				.setParameter("id", memberId)
				.executeUpdate();
	}

	public void scheduleFiles(long memberId, Instant now) {
		em.createNativeQuery(
				"""
						update report set deleted_at=coalesce(deleted_at,:now), updated_at=:now where member_id=:id
						""")
				.setParameter("id", memberId)
				.setParameter("now", now)
				.executeUpdate();
		em.createNativeQuery("""
				update report_file set deleted_at=coalesce(deleted_at,:now),
				    cleanup_after=greatest(cleanup_after,:now), filename='deleted', sha256=null, updated_at=:now
				where report_id in(select id from report where member_id=:id)
				""").setParameter("id", memberId).setParameter("now", now).executeUpdate();
		// 중단된 원격 저장의 안전 유예는 단축하지 않는다.
		em.createNativeQuery(
				"""
						update report_intake_request set source_cleanup_after=greatest(source_cleanup_after,:now),
						    reserved_filename=null, response_body='{}'::jsonb, updated_at=:now
						where member_id=:id and report_id is null and source_object_key is not null and source_deleted_at is null
						""")
				.setParameter("id", memberId)
				.setParameter("now", now)
				.executeUpdate();
	}

	public void eraseDocumentContent(long memberId) {
		// 접수의 FK를 먼저 해제한다. 보고서 없는 원본은 S3 정리 완료 전까지 보존한다.
		update("""
				delete from report_intake_request where member_id=:id
				and (report_id is not null or source_object_key is null or source_deleted_at is not null)
				""", memberId);
		update("""
				delete from issue_group where report_analysis_id in(
				    select a.id from report_analysis a join report_content c on c.id=a.content_id
				    join report r on r.id=c.report_id where r.member_id=:id)
				""", memberId);
		update("""
				delete from report_analysis_area_result where report_analysis_id in(
				    select a.id from report_analysis a join report_content c on c.id=a.content_id
				    join report r on r.id=c.report_id where r.member_id=:id)
				""", memberId);
		update("""
				delete from analysis_result_report where report_analysis_id in(
				    select a.id from report_analysis a join report_content c on c.id=a.content_id
				    join report r on r.id=c.report_id where r.member_id=:id)
				""", memberId);
		update("""
				delete from report_analysis_step where report_analysis_id in(
				    select a.id from report_analysis a join report_content c on c.id=a.content_id
				    join report r on r.id=c.report_id where r.member_id=:id)
				""", memberId);
		update("""
				delete from report_analysis where content_id in(
				    select c.id from report_content c join report r on r.id=c.report_id where r.member_id=:id)
				""", memberId);
		update("delete from report_parse_attempt where report_id in(select id from report where member_id=:id)",
				memberId);
		update("delete from report_content where report_id in(select id from report where member_id=:id)", memberId);
	}

	public boolean hasPendingFiles(long memberId) {
		return (Boolean)em.createNativeQuery("""
				select exists(select 1 from report_file f join report r on r.id=f.report_id
				    where r.member_id=:id and f.s3_deleted_at is null)
				or exists(select 1 from report_intake_request where member_id=:id
				    and source_object_key is not null and source_deleted_at is null)
				""").setParameter("id", memberId).getSingleResult();
	}

	public void eraseRemainingDocuments(long memberId) {
		update("delete from report_intake_request where member_id=:id", memberId);
		update("delete from report_file where report_id in(select id from report where member_id=:id)", memberId);
		update("delete from report where member_id=:id", memberId);
	}

	private void update(String sql, long memberId) {
		em.createNativeQuery(sql).setParameter("id", memberId).executeUpdate();
	}
}
