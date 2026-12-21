package com.example.dongri.inmyticket.service;

import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

import com.example.dongri.inmyticket.domain.BusinessException;
import com.example.dongri.inmyticket.domain.ErrorCode;
import com.example.dongri.inmyticket.config.JwtProvider;
import com.example.dongri.inmyticket.domain.Member;
import com.example.dongri.inmyticket.repository.MemberRepository;

import lombok.RequiredArgsConstructor;

@Service
@Transactional(readOnly = true)
@RequiredArgsConstructor
public class MemberService {

    // 존재하지 않는 loginId용 더미 BCrypt 해시 (특정 평문과 무관, 형식만 유효하면 됨) -
    // 계정 미존재 시에도 동일하게 BCrypt 비교를 수행해 응답시간으로 계정 존재 여부가 드러나지 않게 함
    private static final String DUMMY_PASSWORD_HASH =
            "$2a$10$N9qo8uLOickgx2ZMRZoMyeIjZAgcfl7p92ldGxad68LJZdL17lhWy";

    private final MemberRepository memberRepository;
    private final PasswordEncoder passwordEncoder;
    private final JwtProvider jwtProvider;
    private final LoginAttemptGuard loginAttemptGuard;
    private final PlatformTransactionManager transactionManager;

    @Transactional
    public Long join(Member member) {
        // DB에 저장하기전에 비밀번호를 암호화해서 덮어씌우기
        String encodedPassword = passwordEncoder.encode(member.getPassword());
        member.setPassword(encodedPassword);

        validateDuplicateMember(member);
        memberRepository.save(member);
        return member.getId();
    }

    private void validateDuplicateMember(Member member) {
        memberRepository.findByLoginId(member.getLoginId())
            .ifPresent(m -> {
                throw new BusinessException(ErrorCode.DUPLICATE_LOGIN_ID);
            });
        memberRepository.findByEmail(member.getEmail())
            .ifPresent(m -> {
                throw new BusinessException(ErrorCode.DUPLICATE_EMAIL);
            });
    }

    // 회원 단건 조회 - 회원가입 응답의 Location이 가리키는 곳. 본인 정보만 조회 가능
    public Member findMyself(Long loginMemberId, Long memberId) {
        if (!memberId.equals(loginMemberId)) {
            throw new BusinessException(ErrorCode.FORBIDDEN);
        }
        return memberRepository.findById(memberId)
                .orElseThrow(() -> new BusinessException(ErrorCode.MEMBER_NOT_FOUND));
    }

    /**
     * 로그인 처리 및 JWT 토큰 발급
     */
    // BCrypt 비교(수십 ms)를 DB 트랜잭션 밖에서 함: 회원 조회만 짧은 트랜잭션으로 하고 커넥션을 바로 돌려줌
    // (트랜잭션 없이 repository를 부르면 이 메서드가 끝날 때까지 커넥션을 쥐고 있으므로 조회를 TransactionTemplate으로 감쌈)
    // (클래스 기본 readOnly 트랜잭션 안에서 비교하면 로그인이 몰릴 때 그동안 커넥션을 쥐고 있어 다른 요청이 기다림)
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    public String login(String loginId, String password, String clientIp) {
        // 0. 반복된 로그인 실패가 있었다면 잠금 여부부터 확인 (무차별 대입 방지).
        // (loginId, clientIp) 조합으로 잠그므로, 공격자가 타인의 loginId로 실패를 유발해도
        // 그 계정의 정상적인 로그인(다른 IP)까지 막히지 않는다
        loginAttemptGuard.checkNotLocked(loginId, clientIp);

        // 1. 아이디로 회원 조회
        TransactionTemplate readOnly = new TransactionTemplate(transactionManager);
        readOnly.setReadOnly(true);
        Member member = readOnly.execute(status -> memberRepository.findByLoginId(loginId).orElse(null));

        // 2. 비밀번호 검증 - 계정이 없어도 더미 해시로 동일하게 BCrypt 비교를 수행해
        // 응답시간 차이로 계정 존재 여부가 드러나는 타이밍 사이드채널을 막음
        String hashToCompare = (member != null) ? member.getPassword() : DUMMY_PASSWORD_HASH;
        boolean passwordMatches = passwordEncoder.matches(password, hashToCompare);

        // 3. 아이디 없음/비밀번호 불일치를 동일한 메시지로 응답 (계정 존재 여부 노출 방지)
        if (member == null || !passwordMatches) {
            loginAttemptGuard.recordFailure(loginId, clientIp);
            throw new BusinessException(ErrorCode.LOGIN_FAILED);
        }

        // 4. 로그인 성공 시 실패 기록 초기화 후 JWT 토큰 구워서 리턴
        loginAttemptGuard.recordSuccess(loginId, clientIp);
        return jwtProvider.createToken(member.getId(), member.getLoginId(), member.getRole().name());
    }
     
    
}
