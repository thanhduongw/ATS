package iuh.fit.se.offer.offer;

import iuh.fit.se.offer.client.ApplicationServiceClient;
import iuh.fit.se.offer.client.AuthServiceClient;
import iuh.fit.se.offer.client.CandidateServiceClient;
import iuh.fit.se.offer.client.MasterDataServiceClient;
import iuh.fit.se.offer.client.RecruitmentServiceClient;
import iuh.fit.se.offer.client.dto.ApplicationSummaryResponse;
import iuh.fit.se.offer.client.dto.CatalogItemResponse;
import iuh.fit.se.offer.client.dto.JobPostingSummaryResponse;
import iuh.fit.se.offer.client.dto.UserSummaryResponse;
import iuh.fit.se.offer.common.PageResponse;
import iuh.fit.se.offer.event.AuditEventPublisher;
import iuh.fit.se.offer.event.OfferEventPublisher;
import iuh.fit.se.offer.exception.BusinessException;
import iuh.fit.se.offer.offer.dto.*;
import iuh.fit.se.offer.security.AuthorizationPolicy;
import iuh.fit.se.offer.security.CurrentUser;
import lombok.RequiredArgsConstructor;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Sort;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.Stream;

@Service
@RequiredArgsConstructor
public class OfferService {

    private static final String STAGE_TYPE_OFFER = "OFFER";
    private static final Set<OfferStatus> NON_TERMINAL = Set.of(
            OfferStatus.DRAFT, OfferStatus.PENDING_APPROVAL, OfferStatus.APPROVED);
    private static final Set<OfferStatus> CANDIDATE_VISIBLE_STATUSES = Set.of(
            OfferStatus.APPROVED, OfferStatus.ACCEPTED, OfferStatus.DECLINED, OfferStatus.EXPIRED);
    /**
     * Offer con chiem mot suat tuyen dung. REJECTED va DECLINED tra suat lai cho tin tuyen dung,
     * nho vay HR offer duoc cho ung vien xep sau khi nguoi duoc chon tu choi.
     */
    private static final Set<OfferStatus> HEADCOUNT_CONSUMING = Set.of(
            OfferStatus.DRAFT, OfferStatus.PENDING_APPROVAL,
            OfferStatus.APPROVED, OfferStatus.ACCEPTED);

    private final OfferRepository offerRepository;
    private final ApplicationServiceClient applicationServiceClient;
    private final AuthServiceClient authServiceClient;
    private final MasterDataServiceClient masterDataServiceClient;
    private final CandidateServiceClient candidateServiceClient;
    private final RecruitmentServiceClient recruitmentServiceClient;
    private final OfferEventPublisher offerEventPublisher;
    private final AuditEventPublisher auditEventPublisher;
    private final OfferPdfService offerPdfService;

    public PageResponse<OfferResponse> getAll(
            CurrentUser actor, Long applicationId, Long jobPostingId,
            OfferStatus status, LocalDate createdFrom, LocalDate createdTo,
            Integer page, Integer size) {

        Long candidateId = null;
        Long scopeDepartmentId = null;
        AuthorizationPolicy.Role role = AuthorizationPolicy.roleOf(actor);
        if (role == AuthorizationPolicy.Role.CANDIDATE) {
            candidateId = resolveCandidateId(actor.userId());
        } else if (role == AuthorizationPolicy.Role.HIRING_MANAGER) {
            // Manager khong con duyet offer, chi theo doi ket qua offer cua phong ban minh.
            scopeDepartmentId = actor.departmentId();
        } else {
            // COMPANY_ADMIN va HR (RECRUITER) deu xem duoc toan bo offer cua cong ty.
            AuthorizationPolicy.requireHr(actor);
        }

        var spec = OfferSpecifications.build(
                candidateId, null, applicationId, jobPostingId, status,
                createdFrom != null ? createdFrom.atStartOfDay() : null,
                createdTo != null ? createdTo.atTime(LocalTime.MAX) : null,
                scopeDepartmentId, null, null,
                role == AuthorizationPolicy.Role.CANDIDATE);

        Map<Long, String> userNameMap = role == AuthorizationPolicy.Role.CANDIDATE
                ? Map.of()
                : buildUserNameMap();
        Map<Long, String> contractTypeMap = buildCatalogMap(masterDataServiceClient.getContractTypes());
        Map<Long, String> reasonMap = buildCatalogMap(masterDataServiceClient.getRejectionReasons());

        if (page == null && size == null) {
            List<Offer> all = offerRepository.findAll(spec, Sort.by(Sort.Direction.DESC, "createdAt"));
            return PageResponse.unpaged(all.stream()
                    .map(o -> forViewer(toResponse(o, userNameMap, contractTypeMap, reasonMap), role))
                    .toList());
        }

        var pageable = PageRequest.of(
                page != null ? page : 0,
                size != null ? size : 20,
                Sort.by(Sort.Direction.DESC, "createdAt"));
        var result = offerRepository.findAll(spec, pageable)
                .map(offer -> forViewer(toResponse(offer, userNameMap, contractTypeMap, reasonMap), role));
        return PageResponse.of(result);
    }

    public OfferResponse getById(CurrentUser actor, Long id) {
        Offer offer = findById(id);
        assertCanView(offer, actor);
        Map<Long, String> userNameMap =
                AuthorizationPolicy.roleOf(actor) == AuthorizationPolicy.Role.CANDIDATE
                        ? Map.of() : buildUserNameMap();
        return forViewer(toResponse(offer, userNameMap,
                buildCatalogMap(masterDataServiceClient.getContractTypes()),
                buildCatalogMap(masterDataServiceClient.getRejectionReasons())),
                AuthorizationPolicy.roleOf(actor));
    }

    public List<CandidateOfferResponse> getMyOffers(CurrentUser actor) {
        AuthorizationPolicy.requireCandidate(actor);
        long candidateId = resolveCandidateId(actor.userId());
        var spec = OfferSpecifications.build(
                candidateId, null, null, null, null,
                null, null, null, null, null, true);
        Map<Long, String> contractTypeMap = buildCatalogMap(
                masterDataServiceClient.getContractTypes());
        Map<Long, String> reasonMap = buildCatalogMap(
                masterDataServiceClient.getRejectionReasons());
        return offerRepository.findAll(spec, Sort.by(Sort.Direction.DESC, "createdAt")).stream()
                .map(offer -> toCandidateResponse(offer, contractTypeMap, reasonMap))
                .toList();
    }

    @Transactional
    public CandidateOfferResponse getMyOffer(CurrentUser actor, Long id) {
        AuthorizationPolicy.requireCandidate(actor);
        Offer offer = findById(id);
        assertCandidateOwns(actor.userId(), offer);
        requireCandidateVisible(offer);
        recordCandidateView(offer);
        return toCandidateResponse(
                offer,
                buildCatalogMap(masterDataServiceClient.getContractTypes()),
                buildCatalogMap(masterDataServiceClient.getRejectionReasons()));
    }

    public byte[] generateOfferPdf(CurrentUser actor, Long id) {
        Offer offer = findById(id);
        assertCanView(offer, actor);
        // Thư mời PDF có lương: Đại diện phòng ban không được tải (DS06 "Quyền hiển thị").
        if (AuthorizationPolicy.roleOf(actor) == AuthorizationPolicy.Role.HIRING_MANAGER) {
            throw new AccessDeniedException("Đại diện phòng ban không xem được thư mời có lương");
        }

        String companyName = authServiceClient.getCompany().name();
        Map<Long, String> contractTypeMap = buildCatalogMap(masterDataServiceClient.getContractTypes());
        String contractTypeName = contractTypeMap.getOrDefault(offer.getContractTypeId(), "N/A");

        return offerPdfService.generate(offer, companyName, contractTypeName);
    }

    /** Internal / Feign không cần role */
    public OfferResponse getById(Long id) {
        Offer offer = findById(id);
        return toResponse(offer, buildUserNameMap(),
                buildCatalogMap(masterDataServiceClient.getContractTypes()),
                buildCatalogMap(masterDataServiceClient.getRejectionReasons()));
    }

    /**
     * Tạo thư mời (bản nháp). Vòng đời: DRAFT → APPROVED (đã gửi) → ACCEPTED / DECLINED / EXPIRED;
     * thư cũ còn đi đường DRAFT → PENDING_APPROVAL → APPROVED / REJECTED. Mỗi hồ sơ chỉ có một thư
     * "đang sống" tại một thời điểm, và thư chiếm một suất tuyển của tin nên phải kiểm còn suất trước khi tạo.
     */
    @Transactional
    public OfferResponse create(CurrentUser actor, OfferCreateRequest req) {
        AuthorizationPolicy.requireHr(actor);
        ApplicationSummaryResponse application = fetchApplicationSummary(req.applicationId());

        if (!STAGE_TYPE_OFFER.equals(application.currentStageType())) {
            throw new BusinessException(
                    "Chỉ tạo thư mời khi hồ sơ đã đến giai đoạn Thư mời");
        }

        boolean hasActiveOffer = offerRepository
                .findByApplicationIdAndDeletedAtIsNullOrderByCreatedAtDesc(req.applicationId())
                .stream()
                .anyMatch(o -> NON_TERMINAL.contains(o.getStatus()) || o.getStatus() == OfferStatus.ACCEPTED);
        if (hasActiveOffer) {
            throw new BusinessException("Hồ sơ này đã có thư mời đang xử lý hoặc đã được nhận");
        }

        requireDeadlineBeforeStart(req.responseDeadline(), req.startDate());
        validateContractType(req.contractTypeId());
        validateApprover(req.approverId());
        JobPostingSummaryResponse posting = requireHeadcountAvailable(application.jobPostingId());

        Offer saved = offerRepository.save(Offer.builder()
                .applicationId(application.id())
                .jobPostingId(application.jobPostingId())
                .departmentId(application.departmentId())
                .assignedRecruiterId(application.assignedRecruiterId())
                .candidateId(application.candidateId())
                .candidateNameSnapshot(application.candidateName())
                .candidateEmailSnapshot(application.candidateEmail())
                .candidatePhoneSnapshot(resolveCandidatePhone(application.candidateId()))
                .jobTitleSnapshot(posting == null ? null : posting.title())
                .salaryOffered(req.salaryOffered())
                .contractTypeId(req.contractTypeId())
                .startDate(req.startDate())
                .startTime(req.startTime())
                .probationMonths(req.probationMonths())
                .reportingManager(req.reportingManager())
                .workLocationId(req.workLocationId() != null
                        ? req.workLocationId()
                        : (posting == null ? null : posting.workLocationId()))
                .currency(req.currency() != null ? req.currency() : "VND")
                .payFrequency(req.payFrequency() != null ? req.payFrequency() : "MONTHLY")
                .performanceBonus(req.performanceBonus())
                .annualLeaveDays(req.annualLeaveDays())
                .responseDeadline(req.responseDeadline())
                .benefits(req.benefits())
                .allowance(req.allowance())
                .note(req.note())
                .candidateVisibleNote(req.candidateVisibleNote())
                .requesterId(actor.userId())
                .approverId(req.approverId())
                .status(OfferStatus.DRAFT)
                .build());

        auditEventPublisher.publish(actor.userId(), "OFFER_CREATED", "OFFER", saved.getId(), null);
        return getById(saved.getId());
    }

    @Transactional
    public OfferResponse update(Long id, CurrentUser actor, OfferUpdateRequest req) {
        Offer offer = findById(id);
        fetchApplicationSummary(offer.getApplicationId());
        AuthorizationPolicy.requireOwnerOrAdmin(actor, offer.getRequesterId());

        if (offer.getStatus() != OfferStatus.DRAFT) {
            throw new BusinessException("Chỉ sửa được thư mời ở trạng thái nháp");
        }

        requireDeadlineBeforeStart(req.responseDeadline(), req.startDate());
        validateContractType(req.contractTypeId());
        validateApprover(req.approverId());

        offer.setSalaryOffered(req.salaryOffered());
        offer.setContractTypeId(req.contractTypeId());
        offer.setStartDate(req.startDate());
        offer.setStartTime(req.startTime());
        offer.setProbationMonths(req.probationMonths());
        offer.setReportingManager(req.reportingManager());
        offer.setWorkLocationId(req.workLocationId());
        offer.setCurrency(req.currency() != null ? req.currency() : "VND");
        offer.setPayFrequency(req.payFrequency() != null ? req.payFrequency() : "MONTHLY");
        offer.setPerformanceBonus(req.performanceBonus());
        offer.setAnnualLeaveDays(req.annualLeaveDays());
        offer.setResponseDeadline(req.responseDeadline());
        offer.setBenefits(req.benefits());
        offer.setAllowance(req.allowance());
        offer.setNote(req.note());
        offer.setCandidateVisibleNote(req.candidateVisibleNote());
        offer.setApproverId(req.approverId());

        offerRepository.save(offer);
        return getById(id);
    }

    @Transactional
    public OfferResponse submit(Long id, CurrentUser actor) {
        Offer offer = findById(id);
        fetchApplicationSummary(offer.getApplicationId());
        AuthorizationPolicy.requireOwnerOrAdmin(actor, offer.getRequesterId());

        if (offer.getStatus() != OfferStatus.DRAFT) {
            throw new BusinessException("Chỉ gửi được thư mời đang ở trạng thái nháp");
        }
        offer.setStatus(OfferStatus.PENDING_APPROVAL);
        offer.setSubmittedAt(LocalDateTime.now());
        offerRepository.save(offer);
        return getById(id);
    }

    /**
     * Gửi thư mời thẳng cho ứng viên, không qua bước duyệt riêng (docs/UI R26, R27; quyết định B2 =
     * phương án 2): Bản nháp → Đã gửi trong một giao dịch. Sau khi gửi, điều khoản bị niêm phong
     * (trigger DB chặn sửa) — muốn đổi thì phải thu hồi và soạn thư mới.
     * Thư cũ đang ở PENDING_APPROVAL vẫn dùng submit/approve như trước.
     */
    @Transactional
    public OfferResponse send(Long id, CurrentUser actor) {
        AuthorizationPolicy.requireHr(actor);
        Offer offer = findById(id);
        fetchApplicationSummary(offer.getApplicationId());

        if (offer.getStatus() != OfferStatus.DRAFT) {
            throw new BusinessException("Chỉ gửi được thư mời đang ở trạng thái bản nháp");
        }
        if (offer.getResponseDeadline() != null && offer.getResponseDeadline().isBefore(LocalDateTime.now())) {
            throw new BusinessException("Hạn phản hồi đã qua, hãy chọn hạn mới trước khi gửi");
        }
        LocalDateTime now = LocalDateTime.now();
        offer.setStatus(OfferStatus.APPROVED);
        offer.setSubmittedAt(now);
        offer.setApprovedAt(now);
        offer.setApproverId(actor.userId());
        seal(offer);
        offerRepository.save(offer);

        offerEventPublisher.publishOfferApproved(
                offer.getId(),
                offer.getApplicationId(),
                offer.getRequesterId(),
                offer.getCandidateId(),
                offer.getJobTitleSnapshot());
        auditEventPublisher.publish(actor.userId(), "OFFER_SENT", "OFFER", offer.getId(), null);
        return getById(id);
    }

    @Transactional
    public OfferResponse approve(Long id, CurrentUser actor) {
        Offer offer = findById(id);
        AuthorizationPolicy.requireAssignedOrAdmin(actor, offer.getApproverId());

        if (offer.getStatus() != OfferStatus.PENDING_APPROVAL) {
            throw new BusinessException("Chỉ duyệt được thư mời đang chờ duyệt");
        }
        offer.setStatus(OfferStatus.APPROVED);
        offer.setApprovedAt(LocalDateTime.now());
        seal(offer);
        offerRepository.save(offer);

        Long candidateUserId = resolveCandidateUserId(offer.getCandidateId());
        offerEventPublisher.publishOfferApproved(
                offer.getId(),
                offer.getApplicationId(),
                offer.getRequesterId(),
                offer.getCandidateId(),
                offer.getJobTitleSnapshot());
        auditEventPublisher.publish(actor.userId(), "OFFER_APPROVED", "OFFER", offer.getId(), null);

        return getById(id);
    }

    @Transactional
    public OfferResponse reject(Long id, CurrentUser actor, OfferRejectRequest req) {
        Offer offer = findById(id);
        AuthorizationPolicy.requireAssignedOrAdmin(actor, offer.getApproverId());

        if (offer.getStatus() != OfferStatus.PENDING_APPROVAL) {
            throw new BusinessException("Chỉ từ chối được thư mời đang chờ duyệt");
        }
        offer.setStatus(OfferStatus.REJECTED);
        offer.setRejectReason(req.reason());
        offerRepository.save(offer);

        auditEventPublisher.publish(
                actor.userId(), "OFFER_REJECTED", "OFFER", offer.getId(), req.reason());
        return getById(id);
    }

    /**
     * Ứng viên nhận thư. Service này chỉ đổi trạng thái thư rồi phát sự kiện; việc chuyển hồ sơ sang "Đã tuyển"
     * và đóng các đơn khác của ứng viên do application-service xử lý khi nhận sự kiện.
     */
    @Transactional
    public CandidateOfferResponse accept(Long id, CurrentUser actor) {
        Offer offer = findById(id);
        fetchApplicationSummary(offer.getApplicationId());
        assertCandidateOwns(actor.userId(), offer);

        if (offer.getStatus() != OfferStatus.APPROVED) {
            throw new BusinessException("Chỉ nhận được thư mời đã gửi");
        }
        if (offer.getResponseDeadline() != null
                && offer.getResponseDeadline().isBefore(LocalDateTime.now())) {
            throw new BusinessException("Thư mời đã hết hạn phản hồi");
        }

        seal(offer); // thư gửi trước khi có niêm phong
        offer.setStatus(OfferStatus.ACCEPTED);
        offer.setCandidateRespondedAt(LocalDateTime.now());
        offer.setCandidateRespondedByUserId(actor.userId());
        offerRepository.save(offer);

        // The application stage transition is owned by application-service and is driven by this
        // event. A synchronous call is not possible here: the actor is a CANDIDATE, and the old
        // "SYSTEM" role header is rejected by the downstream trusted-header filter.
        offerEventPublisher.publishOfferAccepted(
                offer.getId(), offer.getApplicationId(),
                offer.getRequesterId(), offer.getCandidateNameSnapshot(),
                actor.userId(), offer.getJobTitleSnapshot());
        auditEventPublisher.publish(actor.userId(), "OFFER_ACCEPTED", "OFFER", offer.getId(), null);
        // Tin đủ người thì tự đóng: báo số thư mời đã nhận, recruitment-service so với chỉ tiêu của tin.
        if (offer.getJobPostingId() != null) {
            long accepted = offerRepository.countByJobPostingIdAndStatusInAndDeletedAtIsNull(
                    offer.getJobPostingId(), java.util.List.of(OfferStatus.ACCEPTED));
            offerEventPublisher.publishPostingHiredCount(offer.getJobPostingId(), accepted);
        }
        // Candidate-facing DTO: the internal OfferResponse needs an internal-staff name map the
        // candidate is not allowed to read, and it would expose requester/approver identities.
        return toCandidateResponse(
                offer,
                buildCatalogMap(masterDataServiceClient.getContractTypes()),
                buildCatalogMap(masterDataServiceClient.getRejectionReasons()));
    }

    @Transactional
    public CandidateOfferResponse decline(
            Long id, CurrentUser actor, OfferDeclineRequest req) {
        Offer offer = findById(id);
        fetchApplicationSummary(offer.getApplicationId());
        assertCandidateOwns(actor.userId(), offer);

        if (offer.getStatus() != OfferStatus.APPROVED) {
            throw new BusinessException("Chỉ từ chối được thư mời đã gửi");
        }
        if (offer.getResponseDeadline() != null
                && offer.getResponseDeadline().isBefore(LocalDateTime.now())) {
            throw new BusinessException("Thư mời đã hết hạn phản hồi");
        }

        seal(offer); // thư gửi trước khi có niêm phong
        offer.setStatus(OfferStatus.DECLINED);
        offer.setCandidateRespondedAt(LocalDateTime.now());
        offer.setCandidateRespondedByUserId(actor.userId());
        offer.setDeclineReasonId(req.declineReasonId());
        offer.setDeclineNote(req.note());
        offerRepository.save(offer);

        // See accept(): application-service reacts to this event instead of being called with a
        // forged "SYSTEM" identity.
        offerEventPublisher.publishOfferDeclined(
                offer.getId(), offer.getApplicationId(),
                offer.getRequesterId(), offer.getCandidateNameSnapshot(), req.note(),
                req.declineReasonId(), actor.userId(), offer.getJobTitleSnapshot());
        auditEventPublisher.publish(
                actor.userId(), "OFFER_DECLINED", "OFFER", offer.getId(), req.note());
        // See accept(): candidate responses use the candidate-facing DTO.
        return toCandidateResponse(
                offer,
                buildCatalogMap(masterDataServiceClient.getContractTypes()),
                buildCatalogMap(masterDataServiceClient.getRejectionReasons()));
    }

    /**
     * Chuyển thư đã gửi quá hạn phản hồi sang EXPIRED (docs/UI R25 "Hết hạn"; quyết định B4).
     * Hồ sơ ứng tuyển giữ nguyên ở giai đoạn Thư mời; suất tuyển được trả lại (EXPIRED không nằm
     * trong HEADCOUNT_CONSUMING) để HR soạn thư mới nếu muốn. Trả về số thư đã chuyển.
     */
    @Transactional
    public int expireOverdue(LocalDateTime now) {
        List<Offer> due = offerRepository.findByStatusAndResponseDeadlineBeforeAndDeletedAtIsNull(
                OfferStatus.APPROVED, now);
        for (Offer offer : due) {
            seal(offer);
            offer.setStatus(OfferStatus.EXPIRED);
            offer.setExpiredAt(now);
            offerRepository.save(offer);
            auditEventPublisher.publish(null, "OFFER_EXPIRED", "OFFER", offer.getId(), null);
        }
        return due.size();
    }

    /** Niêm phong điều khoản thư mời khi gửi (DB: ck_offer_sealed_matches_issued). Gọi lại không đổi gì. */
    static void seal(Offer offer) {
        if (offer.getIssuedAt() == null) {
            offer.setIssuedAt(offer.getApprovedAt() != null ? offer.getApprovedAt() : LocalDateTime.now());
        }
        if (offer.getSealedAt() == null) {
            offer.setSealedAt(OffsetDateTime.now());
        }
    }

    /** Đếm lượt ứng viên mở thư mời đang chờ phản hồi (R43, UR17). */
    static void recordCandidateView(Offer offer) {
        if (offer.getStatus() != OfferStatus.APPROVED) return;
        int count = offer.getCandidateViewCount() == null ? 0 : offer.getCandidateViewCount();
        offer.setCandidateViewCount(count + 1);
        offer.setCandidateLastViewedAt(LocalDateTime.now());
    }

    @Transactional
    public void softDelete(Long id, CurrentUser actor) {
        Offer offer = findById(id);
        fetchApplicationSummary(offer.getApplicationId());
        AuthorizationPolicy.requireOwnerOrAdmin(actor, offer.getRequesterId());
        if (offer.getStatus() == OfferStatus.ACCEPTED) {
            throw new BusinessException("Không xoá được thư mời ứng viên đã nhận");
        }
        offer.setDeletedAt(LocalDateTime.now());
        offerRepository.save(offer);
        auditEventPublisher.publish(actor.userId(), "OFFER_DELETED", "OFFER", id, null);
    }

    void assertCanView(Offer offer, CurrentUser actor) {
        AuthorizationPolicy.Role role = AuthorizationPolicy.roleOf(actor);
        // COMPANY_ADMIN va HR (RECRUITER) deu phu trach toan cong ty, khong gioi han phong ban.
        if (role == AuthorizationPolicy.Role.COMPANY_ADMIN
                || role == AuthorizationPolicy.Role.RECRUITER) {
            return;
        }
        boolean sameDepartment = actor.departmentId() != null
                && actor.departmentId().equals(offer.getDepartmentId());
        if (role == AuthorizationPolicy.Role.HIRING_MANAGER) {
            // Manager chi theo doi ket qua offer cua phong ban, khong con quyen duyet.
            if (!sameDepartment) {
                throw new AccessDeniedException("Thư mời thuộc phòng ban khác");
            }
            return;
        }
        if (role == AuthorizationPolicy.Role.CANDIDATE) {
            assertCandidateOwns(actor.userId(), offer);
            requireCandidateVisible(offer);
            return;
        }
        throw new AccessDeniedException("Bạn không có quyền xem thư mời này");
    }

    private void assertCandidateOwns(Long userId, Offer offer) {
        long candidateId = resolveCandidateId(userId);
        if (!Objects.equals(offer.getCandidateId(), candidateId)) {
            throw new AccessDeniedException("Đây không phải thư mời của bạn");
        }
    }

    private void requireCandidateVisible(Offer offer) {
        if (!CANDIDATE_VISIBLE_STATUSES.contains(offer.getStatus())) {
            throw new AccessDeniedException("Thư mời chưa được gửi cho ứng viên");
        }
    }

    private long resolveCandidateId(Long userId) {
        try {
            return candidateServiceClient.getByUserId(userId).id();
        } catch (Exception e) {
            throw new BusinessException("Không tìm thấy hồ sơ ứng viên gắn với tài khoản");
        }
    }

    private Long resolveCandidateUserId(Long candidateId) {
        try {
            return candidateServiceClient.getCandidateSummary(candidateId).userId();
        } catch (Exception e) {
            return null;
        }
    }

    private ApplicationSummaryResponse fetchApplicationSummary(Long applicationId) {
        try {
            return applicationServiceClient.getApplicationSummary(applicationId);
        } catch (Exception e) {
            throw new BusinessException("Không tìm thấy hồ sơ ứng tuyển");
        }
    }

    private void validateContractType(Long id) {
        boolean valid = masterDataServiceClient.getContractTypes().stream()
                .anyMatch(c -> c.id().equals(id));
        if (!valid) throw new BusinessException("Loại hợp đồng không hợp lệ");
    }

    /**
     * Offer do HR chot nen nguoi duyet cung la HR hoac Company Admin. Nguoi tao duoc phep tu duyet
     * offer cua chinh minh — day la quy tac nghiep vu da chot, khong phai thieu kiem tra.
     */
    private void validateApprover(Long approverId) {
        List<UserSummaryResponse> eligible = Stream.concat(
                authServiceClient.getUsers("RECRUITER").stream(),
                authServiceClient.getUsers("COMPANY_ADMIN").stream()
        ).toList();
        boolean valid = eligible.stream().anyMatch(u -> u.id().equals(approverId));
        if (!valid) {
            throw new BusinessException("Người duyệt phải là HR hoặc Company Admin");
        }
    }

    /**
     * Chan tao them offer khi tin tuyen dung da dung het so luong tuyen cua requisition.
     * Offer tao truoc khi co cot job_posting_id mang gia tri null nen khong tinh vao han muc.
     */
    /** Ứng viên phải trả lời trước ngày đi làm (ràng buộc ck_offer_deadline_before_start ở DB) — báo rõ thay vì lỗi 500. */
    private void requireDeadlineBeforeStart(LocalDateTime responseDeadline, java.time.LocalDate startDate) {
        if (responseDeadline != null && startDate != null && !responseDeadline.toLocalDate().isBefore(startDate)) {
            throw new BusinessException("Hạn phản hồi phải trước ngày bắt đầu làm việc");
        }
    }

    private JobPostingSummaryResponse requireHeadcountAvailable(Long jobPostingId) {
        if (jobPostingId == null) return null;

        JobPostingSummaryResponse posting;
        try {
            posting = recruitmentServiceClient.getPosting(jobPostingId);
        } catch (Exception e) {
            throw new BusinessException("Không đọc được số lượng tuyển của tin tuyển dụng");
        }
        if (posting == null || posting.headcount() == null || posting.headcount() <= 0) return posting;

        long issued = offerRepository.countByJobPostingIdAndStatusInAndDeletedAtIsNull(
                jobPostingId, HEADCOUNT_CONSUMING);
        if (issued >= posting.headcount()) {
            throw new BusinessException(
                    "Tin tuyển dụng này đã dùng hết " + posting.headcount()
                            + " suất tuyển. Hãy huỷ một thư mời đang xử lý trước khi tạo thư mời mới.");
        }
        return posting;
    }

    /** Best-effort: thieu so dien thoai khong duoc phep chan viec tao offer. */
    private String resolveCandidatePhone(Long candidateId) {
        try {
            return candidateServiceClient.getCandidateSummary(candidateId).phone();
        } catch (Exception e) {
            return null;
        }
    }

    private Map<Long, String> buildUserNameMap() {
        List<UserSummaryResponse> users = authServiceClient.getUsers(null);
        if (users == null) return Map.of();
        return users.stream()
                .collect(Collectors.toMap(UserSummaryResponse::id, UserSummaryResponse::fullName, (a, b) -> a));
    }

    private CandidateOfferResponse toCandidateResponse(
            Offer offer, Map<Long, String> contractTypeMap, Map<Long, String> reasonMap) {
        return new CandidateOfferResponse(
                offer.getId(),
                offer.getApplicationId(),
                offer.getCandidateNameSnapshot(),
                offer.getJobTitleSnapshot(),
                offer.getSalaryOffered(),
                offer.getContractTypeId(),
                contractTypeMap.get(offer.getContractTypeId()),
                offer.getStartDate(),
                offer.getProbationMonths(),
                offer.getReportingManager(),
                offer.getWorkLocationId(),
                offer.getCurrency(),
                offer.getPayFrequency(),
                offer.getPerformanceBonus(),
                offer.getAnnualLeaveDays(),
                offer.getResponseDeadline(),
                offer.getBenefits(),
                offer.getAllowance(),
                offer.getCandidateVisibleNote(),
                offer.getStatus(),
                offer.getDeclineReasonId() == null
                        ? null : reasonMap.get(offer.getDeclineReasonId()),
                offer.getDeclineNote(),
                offer.getCreatedAt(),
                offer.getStartTime());
    }

    private Map<Long, String> buildCatalogMap(List<CatalogItemResponse> items) {
        if (items == null) return Map.of();
        return items.stream()
                .collect(Collectors.toMap(CatalogItemResponse::id, CatalogItemResponse::name, (a, b) -> a));
    }

    private Offer findById(Long id) {
        return offerRepository.findByIdAndDeletedAtIsNull(id)
                .orElseThrow(() -> new BusinessException("Không tìm thấy thư mời"));
    }

    /**
     * Ẩn thông tin lương với Đại diện phòng ban — thiết kế docs/UI (DS06 "Quyền hiển thị"):
     * "Đại diện phòng ban không thấy lương trong thư mời". Ẩn lương gộp, phụ cấp, thưởng hiệu suất
     * và ghi chú nội bộ (thường ghi mức lương thương lượng, xem R24/R26).
     */
    static OfferResponse forViewer(OfferResponse r, AuthorizationPolicy.Role role) {
        if (role != AuthorizationPolicy.Role.HIRING_MANAGER) return r;
        return new OfferResponse(
                r.id(), r.applicationId(), r.candidateName(), r.candidateEmail(), r.candidatePhone(),
                r.jobTitle(),
                null,
                r.contractTypeId(), r.contractTypeName(), r.startDate(), r.probationMonths(),
                r.reportingManager(), r.workLocationId(), r.currency(), r.payFrequency(),
                null,
                r.annualLeaveDays(), r.responseDeadline(), r.benefits(),
                null,
                null,
                r.candidateVisibleNote(), r.requesterId(), r.requesterName(), r.approverId(), r.approverName(),
                r.status(), r.rejectReason(), r.declineReasonName(), r.declineNote(),
                r.createdAt(), r.submittedAt(), r.approvedAt(),
                r.issuedAt(), r.expiredAt(), r.candidateRespondedAt(),
                r.candidateViewCount(), r.candidateLastViewedAt(), r.startTime());
    }

    private OfferResponse toResponse(
            Offer o,
            Map<Long, String> userNameMap,
            Map<Long, String> contractTypeMap,
            Map<Long, String> reasonMap) {
        return new OfferResponse(
                o.getId(),
                o.getApplicationId(),
                o.getCandidateNameSnapshot() != null ? o.getCandidateNameSnapshot() : "N/A",
                o.getCandidateEmailSnapshot(),
                o.getCandidatePhoneSnapshot(),
                o.getJobTitleSnapshot(),
                o.getSalaryOffered(),
                o.getContractTypeId(),
                contractTypeMap.getOrDefault(o.getContractTypeId(), "N/A"),
                o.getStartDate(),
                o.getProbationMonths(),
                o.getReportingManager(),
                o.getWorkLocationId(),
                o.getCurrency(),
                o.getPayFrequency(),
                o.getPerformanceBonus(),
                o.getAnnualLeaveDays(),
                o.getResponseDeadline(),
                o.getBenefits(),
                o.getAllowance(),
                o.getNote(),
                o.getCandidateVisibleNote(),
                o.getRequesterId(),
                userNameMap.getOrDefault(o.getRequesterId(), "N/A"),
                o.getApproverId(),
                userNameMap.getOrDefault(o.getApproverId(), "N/A"),
                o.getStatus(),
                o.getRejectReason(),
                o.getDeclineReasonId() == null ? null : reasonMap.get(o.getDeclineReasonId()),
                o.getDeclineNote(),
                o.getCreatedAt(),
                o.getSubmittedAt(),
                o.getApprovedAt(),
                o.getIssuedAt(),
                o.getExpiredAt(),
                o.getCandidateRespondedAt(),
                o.getCandidateViewCount(),
                o.getCandidateLastViewedAt(),
                o.getStartTime()
        );
    }
}
