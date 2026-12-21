package com.bareum.server.domain.member.service;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.bareum.server.domain.member.repository.*;

import lombok.RequiredArgsConstructor;

@Service
@RequiredArgsConstructor
public class MemberErasureService {
	private final MemberRepository members;
	private final MemberErasureRepository erasures;
	private final MemberWithdrawalDataRepository data;

	@Transactional
	public boolean purge(long memberId) {
		var member = members.findByIdForUpdate(memberId);
		if (member.isEmpty() || !erasures.existsById(memberId) || !member.get().isWithdrawalCompleted())
			return false;
		if (data.hasPendingFiles(memberId))
			return false;
		data.eraseRemainingDocuments(memberId);
		members.delete(member.get());
		members.flush();
		return true;
	}
}
