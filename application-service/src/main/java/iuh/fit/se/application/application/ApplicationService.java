package iuh.fit.se.application.application;

import iuh.fit.se.application.application.dto.*;
import iuh.fit.se.application.client.AuthServiceClient;
import iuh.fit.se.application.client.CandidateServiceClient;
import iuh.fit.se.application.client.InterviewServiceClient;
import iuh.fit.se.application.client.MasterDataServiceClient;
import iuh.fit.se.application.client.RecruitmentServiceClient;
import iuh.fit.se.application.client.dto.CandidateSummaryResponse;
import iuh.fit.se.application.client.dto.CatalogItemResponse;
import iuh.fit.se.application.client.dto.JobPostingResponse;
import iuh.fit.se.application.client.dto.PipelineResponse;
import iuh.fit.se.application.client.dto.PipelineStageResponse;
import iuh.fit.se.application.client.dto.UserSummaryResponse;
import iuh.fit.se.application.common.PageResponse;
import iuh.fit.se.application.event.AiScoringCompletedEvent;
import iuh.fit.se.application.event.ApplicationEventPublisher;
import iuh.fit.se.application.event.AuditEventPublisher;
import iuh.fit.se.application.exception.BusinessException;
import iuh.fit.se.application.security.AuthorizationPolicy;
import iuh.fit.se.application.security.CurrentUser;
import lombok.RequiredArgsConstructor;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;
import org.springframework.data.domain.Sort;
import org.springframework.data.jpa.domain.Specification;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

@Service
@RequiredArgsConstructor
public class ApplicationService {

    private static final String STAGE_TYPE_REJECTED = "REJECTED";
    private static final String STAGE_TYPE_HIRED = "HIRED";
    // [GIẢI THÍCH] 3 giá trị xếp loại hợp lệ (ai-service v2, docs/DE_XUAT_CHAM_DIEM_CV.md Bước 6):
    // FIT = Phù hợp, NOT_FIT = Không phù hợp, UNCLASSIFIED = Chưa phân loại (để HR xem tay).
    // Dùng để kiểm tra bộ lọc aiTier và sự kiện từ ai-service. Giá trị cũ GOOD_FIT / POTENTIAL_FIT bị từ chối.
    private static final Set<String> AI_TIERS = Set.of("FIT", "NOT_FIT", "UNCLASSIFIED");
    // [GIẢI THÍCH] Xếp loại duy nhất được phép không có điểm: Chưa phân loại vì không tính được điểm.
    private static final String AI_TIER_UNCLASSIFIED = "UNCLASSIFIED";

    private static final String STAGE_TYPE_OFFER = "OFFER";
    /** Loại giai đoạn "ảo" trả cho giao diện khi đơn đóng do ứng viên rút / xoá dữ liệu (DB vẫn lưu REJECTED). */
    public static final String STAGE_TYPE_WITHDRAWN = "WITHDRAWN";
    public static final String CLOSED_WITHDRAWN = "WITHDRAWN";
    public static final String CLOSED_HIRED_ELSEWHERE = "HIRED_ELSEWHERE";
    public static final String CLOSED_DATA_DELETED = "DATA_DELETED";
    public static final String ANONYMIZED_NAME = "Ứng viên đã xoá dữ liệu";
    private static final Map<String, String> CLOSED_REASON_LABEL = Map.of(
            CLOSED_WITHDRAWN, "Ứng viên rút đơn",
            CLOSED_HIRED_ELSEWHERE, "Ngừng xử lý – đã nhận việc",
            CLOSED_DATA_DELETED, "Ứng viên đã xoá dữ liệu");
    private static final String WITHDRAWN_STAGE_NAME = "Đã rút đơn";

    private final ApplicationRepository applicationRepository;
    private final ApplicationHistoryRepository historyRepository;
    private final ApplicationCommentRepository commentRepository;
    private final CandidateServiceClient candidateServiceClient;
    private final RecruitmentServiceClient recruitmentServiceClient;
    private final MasterDataServiceClient masterDataServiceClient;
    private final AuthServiceClient authServiceClient;
    private final InterviewServiceClient interviewServiceClient;
    private final ApplicationEventPublisher eventPublisher;
    private final AuditEventPublisher auditEventPublisher;

    public PageResponse<ApplicationResponse> getAll(
            CurrentUser actor,
            Long jobPostingId, Long candidateId,
            Long assignedRecruiterId, Long recruitmentSourceId, String stageType,
            LocalDate appliedFrom, LocalDate appliedTo,
            String aiTier, String keyword, String sort,
            Integer page, Integer size) {

        // [GIẢI THÍCH] Bộ lọc xếp loại không hợp lệ -> BusinessException -> HTTP 400.
        if (aiTier != null && !aiTier.isBlank() && !AI_TIERS.contains(aiTier)) {
            throw new BusinessException("Xếp loại AI không hợp lệ: " + aiTier);
        }
        // [GIẢI THÍCH] Cách sắp xếp danh sách theo tham số sort (null = mặc định mới nộp trước).
        Comparator<Application> order = listOrder(sort);
        Long effectiveCandidateId = candidateId;
        AuthorizationPolicy.Role role = AuthorizationPolicy.roleOf(actor);
        Long scopeDepartmentId = null;
        boolean restrictToScope = false;
        if (role == AuthorizationPolicy.Role.CANDIDATE) {
            effectiveCandidateId = resolveCandidateId(actor.userId());
        } else {
            AuthorizationPolicy.requireInternal(actor);
            // HR (RECRUITER) xem duoc toan bo ho so ung tuyen cua cong ty, khong loc theo phong ban.
            if (role == AuthorizationPolicy.Role.HIRING_MANAGER) {
                scopeDepartmentId = actor.departmentId();
                restrictToScope = true;
            }
        }

        Specification<Application> spec = ApplicationSpecifications.build(
                jobPostingId, effectiveCandidateId, assignedRecruiterId, recruitmentSourceId, stageType, aiTier,
                appliedFrom != null ? appliedFrom.atStartOfDay() : null,
                appliedTo != null ? appliedTo.atTime(LocalTime.MAX) : null,
                scopeDepartmentId, null, restrictToScope);
        Specification<Application> keywordSpec = ApplicationSpecifications.keyword(keyword);
        if (keywordSpec != null) spec = spec.and(keywordSpec);

        Map<Long, String> sourceMap = buildMap(masterDataServiceClient.getRecruitmentSources());
        Map<Long, String> reasonMap = buildMap(masterDataServiceClient.getRejectionReasons());
        Map<Long, String> userMap = AuthorizationPolicy.roleOf(actor) == AuthorizationPolicy.Role.CANDIDATE
                ? Map.of()
                : authServiceClient.getUsers(null).stream()
                .collect(Collectors.toMap(UserSummaryResponse::id, UserSummaryResponse::fullName, (a, b) -> a));

        List<Application> scopedApplications = new ArrayList<>(applicationRepository
                .findAll(spec, Sort.by(Sort.Direction.DESC, "createdAt")));
        if (order != null) {
            // [GIẢI THÍCH] Sắp theo điểm AI TRƯỚC khi cắt trang -> đúng trên mọi trang, không chỉ trang đang xem.
            scopedApplications.sort(order); // sort ổn định: cùng điểm thì giữ thứ tự mới nộp trước
        }
        Map<Long, JobPostingResponse> postingMap = buildPostingMap(scopedApplications);
        List<ApplicationResponse> responses = scopedApplications.stream()
                .map(application -> toResponse(application, sourceMap, reasonMap, userMap, postingMap))
                .toList();

        if (page == null && size == null) {
            return PageResponse.unpaged(responses);
        }

        int pageNumber = page != null ? page : 0;
        int pageSize = size != null ? size : 10;
        int fromIndex = Math.min(pageNumber * pageSize, responses.size());
        int toIndex = Math.min(fromIndex + pageSize, responses.size());
        int totalPages = responses.isEmpty() ? 0 : (int) Math.ceil((double) responses.size() / pageSize);
        return new PageResponse<>(responses.subList(fromIndex, toIndex), responses.size(),
                totalPages, pageNumber, pageSize);
    }

    /**
     * Thứ tự danh sách. Mặc định (null) giữ thứ tự mới nộp trước của truy vấn. Sắp theo điểm AI thì
     * hồ sơ chưa có điểm (chưa chấm / đang chấm lần đầu / lỗi / Chưa phân loại không tính được điểm)
     * luôn nằm cuối, cả khi tăng dần.
     * Sắp trong bộ nhớ vì danh sách đã được tải toàn bộ để phân trang.
     */
    // [GIẢI THÍCH] Trả về cách so sánh để sắp xếp: aiScore,desc (cao -> thấp) hoặc aiScore,asc (thấp -> cao).
    // nullsLast: hồ sơ chưa có điểm luôn nằm cuối ở cả hai chiều. Giá trị lạ -> HTTP 400.
    static Comparator<Application> listOrder(String sort) {
        if (sort == null || sort.isBlank() || sort.equals("appliedAt,desc")) {
            return null;
        }
        return switch (sort) {
            case "aiScore,desc" -> Comparator.comparing(Application::getAiScore,
                    Comparator.nullsLast(Comparator.reverseOrder()));
            case "aiScore,asc" -> Comparator.comparing(Application::getAiScore,
                    Comparator.nullsLast(Comparator.naturalOrder()));
            default -> throw new BusinessException("Kiểu sắp xếp không hợp lệ: " + sort);
        };
    }

    /**
     * Áp dụng sự kiện điểm AI vào bản sao trên hồ sơ.
     *
     * @return false nếu không có gì thay đổi: hồ sơ không tồn tại hoặc sự kiện cũ hơn sự kiện đã áp dụng
     */
    // [GIẢI THÍCH] Ghi bản sao điểm AI lên hồ sơ khi nhận sự kiện từ ai-service:
    // - PENDING / PROCESSING: chỉ đổi trạng thái, GIỮ điểm cũ (đang chấm lại vẫn hiện điểm cũ).
    // - COMPLETED: kiểm tra xếp loại hợp lệ; điểm bắt buộc, trừ khi Chưa phân loại (không tính được điểm) rồi ghi.
    // - FAILED: xoá điểm (ai-service cũng đã xoá).
    // Trả về false khi không có dòng nào đổi: hồ sơ không tồn tại hoặc sự kiện đến muộn (cũ hơn lần đã ghi).
    // yield = giá trị trả về của một nhánh case có nhiều dòng.
    public boolean applyAiScore(AiScoringCompletedEvent event) {
        if (event.applicationId() == null || event.status() == null || event.updatedAt() == null) {
            throw new BusinessException("Sự kiện điểm AI thiếu applicationId / status / updatedAt");
        }
        int changed = switch (event.status()) {
            case "PENDING", "PROCESSING" -> applicationRepository.updateAiStatus(
                    event.applicationId(), event.status(), event.updatedAt());
            case "COMPLETED" -> {
                // tier null phải kiểm tra trước: Set.of(...).contains(null) ném NullPointerException.
                if (event.tier() == null || !AI_TIERS.contains(event.tier())) {
                    throw new BusinessException("Sự kiện COMPLETED có xếp loại không hợp lệ: " + event.tier());
                }
                if (event.totalScore() == null && !AI_TIER_UNCLASSIFIED.equals(event.tier())) {
                    throw new BusinessException("Sự kiện COMPLETED thiếu điểm (chỉ Chưa phân loại mới được không có điểm)");
                }
                int n = applicationRepository.updateAiCompleted(
                        event.applicationId(), event.totalScore(), event.tier(), event.updatedAt());
                if (n > 0) {
                    applicationRepository.updateAiInjection(
                            event.applicationId(), Boolean.TRUE.equals(event.injectionDetected()));
                }
                yield n;
            }
            case "FAILED" -> applicationRepository.updateAiFailed(event.applicationId(), event.updatedAt());
            default -> throw new BusinessException("Trạng thái chấm AI không hợp lệ: " + event.status());
        };
        return changed > 0;
    }

    /** Lấy thông tin (title, department) của tất cả job posting liên quan (tránh N+1). */
    private Map<Long, JobPostingResponse> buildPostingMap(List<Application> applications) {
        return applications.stream()
                .map(Application::getJobPostingId)
                .distinct()
                .collect(Collectors.toMap(id -> id, id -> safeGetPosting(id), (a, b) -> a));
    }

    public ApplicationResponse getById(CurrentUser actor, Long id) {
        Application application = findById(id);
        authorizeApplication(actor, application);
        return buildDetailedResponse(
                AuthorizationPolicy.roleOf(actor) != AuthorizationPolicy.Role.CANDIDATE,
                application);
    }

    public List<CandidateApplicationResponse> getMyApplications(CurrentUser actor) {
        AuthorizationPolicy.requireCandidate(actor);
        Long candidateId = resolveCandidateId(actor.userId());
        return applicationRepository
                .findByCandidateIdAndDeletedAtIsNullOrderByCreatedAtDesc(candidateId)
                .stream()
                .map(application -> toCandidateResponse(application))
                .toList();
    }

    public CandidateApplicationResponse getMyApplication(
            CurrentUser actor, Long id) {
        AuthorizationPolicy.requireCandidate(actor);
        Application application = findById(id);
        authorizeApplication(actor, application);
        return toCandidateResponse(application);
    }

    /**
     * Ứng viên tự rút đơn (docs/UI UC06). Từ 16/11/2026 "Đã rút đơn" là trạng thái riêng: đơn vẫn nằm ở bước
     * REJECTED của quy trình (các service khác coi là đã kết thúc) nhưng mang {@code closedReason = WITHDRAWN},
     * giao diện và thông báo hiện "Đã rút đơn" chứ không phải "Từ chối". Không rút được đơn đã kết thúc.
     * Lịch phỏng vấn còn treo do interview-service tự huỷ khi nhận sự kiện application.status_changed.
     */
    @Transactional
    public CandidateApplicationResponse withdrawMyApplication(CurrentUser actor, Long id) {
        AuthorizationPolicy.requireCandidate(actor);
        Application application = findById(id);
        authorizeApplication(actor, application);
        if (STAGE_TYPE_HIRED.equals(application.getCurrentStageType())) {
            throw new BusinessException("Đơn đã ở giai đoạn Đã tuyển, không rút được");
        }
        closeWithoutRejection(application, CLOSED_WITHDRAWN, "Ứng viên rút đơn", actor.userId());
        return toCandidateResponse(findById(id));
    }

    /**
     * Đóng một đơn mà không phải do công ty từ chối (ứng viên rút, đã nhận việc ở vị trí khác, xoá dữ liệu).
     * Đơn về bước REJECTED của quy trình để các service khác coi là đã kết thúc; lý do thật nằm ở closedReason.
     */
    private void closeWithoutRejection(Application application, String closedReason, String note, Long actorUserId) {
        ensureNotTerminal(application);
        PipelineResponse pipeline = masterDataServiceClient.getPipelineById(resolvePipelineId(application));
        PipelineStageResponse rejectedStage = pipeline.stages().stream()
                .filter(s -> STAGE_TYPE_REJECTED.equals(s.stageType()))
                .findFirst()
                .orElseThrow(() -> new BusinessException("Quy trình tuyển dụng không có bước kết thúc (REJECTED)"));

        String previousStageName = application.getCurrentStageName();
        application.setCurrentStageId(rejectedStage.id());
        application.setCurrentStageName(rejectedStage.name());
        application.setCurrentStageOrder(rejectedStage.stageOrder());
        application.setCurrentStageType(rejectedStage.stageType());
        application.setClosedReason(closedReason);
        applicationRepository.save(application);

        String shownStage = CLOSED_HIRED_ELSEWHERE.equals(closedReason) ? rejectedStage.name() : WITHDRAWN_STAGE_NAME;
        saveHistory(application, previousStageName, shownStage, note, actorUserId);
        eventPublisher.publishApplicationStatusChanged(
                application.getId(), application.getJobPostingId(),
                application.getCandidateId(), application.getAssignedRecruiterId(),
                previousStageName, shownStage, rejectedStage.stageType(), closedReason, jobTitleOf(application));
        auditEventPublisher.publish(actorUserId,
                CLOSED_WITHDRAWN.equals(closedReason) ? "APPLICATION_WITHDRAWN" : "APPLICATION_CLOSED",
                "APPLICATION", application.getId(), CLOSED_REASON_LABEL.get(closedReason));
    }

    /** Ứng viên đã chấp nhận thư mời của một đơn: các đơn còn mở khác tự đóng ("Ngừng xử lý – đã nhận việc"). */
    @Transactional
    public int closeOtherOpenApplications(Long hiredApplicationId, Long actorUserId) {
        Application hired = findById(hiredApplicationId);
        int closed = 0;
        for (Application other : applicationRepository
                .findByCandidateIdAndDeletedAtIsNullOrderByCreatedAtDesc(hired.getCandidateId())) {
            if (other.getId().equals(hiredApplicationId) || isTerminal(other)) continue;
            closeWithoutRejection(other, CLOSED_HIRED_ELSEWHERE,
                    "Ứng viên đã nhận việc ở vị trí khác", actorUserId);
            closed++;
        }
        return closed;
    }

    /**
     * Ứng viên xoá dữ liệu cá nhân: đóng các đơn còn mở rồi ẩn danh hoá mọi đơn (tên, email, liên kết CV).
     * Giữ lại dòng dữ liệu để số liệu thống kê không đổi.
     */
    @Transactional
    public int anonymizeCandidate(Long candidateId, Long actorUserId) {
        for (Application application : applicationRepository
                .findByCandidateIdAndDeletedAtIsNullOrderByCreatedAtDesc(candidateId)) {
            if (isTerminal(application)) continue;
            try {
                closeWithoutRejection(application, CLOSED_DATA_DELETED, "Ứng viên xoá dữ liệu cá nhân", actorUserId);
            } catch (RuntimeException e) {
                // Không đóng được (vd masterdata lỗi) thì vẫn phải ẩn danh hoá bên dưới.
            }
        }
        return applicationRepository.anonymizeCandidate(candidateId, ANONYMIZED_NAME);
    }

    /** 3.1: chỉ chuyển sang giai đoạn Thư mời khi hồ sơ đã có ít nhất một đánh giá được nộp. */
    public void requireEvaluationBeforeOffer(Long id) {
        Application application = findById(id);
        if (isTerminal(application)) return; // applyAdvanceStage sẽ báo lỗi đúng câu
        PipelineResponse pipeline = masterDataServiceClient.getPipelineById(resolvePipelineId(application));
        int nextOrder = application.getCurrentStageOrder() + 1;
        boolean nextIsOffer = pipeline.stages().stream()
                .anyMatch(s -> s.stageOrder().equals(nextOrder) && STAGE_TYPE_OFFER.equals(s.stageType()));
        if (!nextIsOffer) return;
        boolean evaluated;
        try {
            evaluated = interviewServiceClient.getEvaluations(id).stream().anyMatch(e -> e.submittedAt() != null);
        } catch (RuntimeException e) {
            throw new BusinessException("Không kiểm tra được đánh giá phỏng vấn, vui lòng thử lại");
        }
        if (!evaluated) {
            throw new BusinessException("Hồ sơ chưa có đánh giá nào được nộp nên chưa chuyển sang Thư mời được");
        }
    }

    private boolean isTerminal(Application application) {
        return STAGE_TYPE_HIRED.equals(application.getCurrentStageType())
                || STAGE_TYPE_REJECTED.equals(application.getCurrentStageType());
    }

    private boolean shownAsWithdrawn(Application a) {
        return CLOSED_WITHDRAWN.equals(a.getClosedReason()) || CLOSED_DATA_DELETED.equals(a.getClosedReason());
    }

    private ApplicationResponse buildDetailedResponse(
            boolean includeInternalUserNames, Application application) {
        Map<Long, String> sourceMap = buildMap(masterDataServiceClient.getRecruitmentSources());
        Map<Long, String> reasonMap = buildMap(masterDataServiceClient.getRejectionReasons());
        Map<Long, String> userMap = includeInternalUserNames
                ? authServiceClient.getUsers(null).stream()
                .collect(Collectors.toMap(UserSummaryResponse::id, UserSummaryResponse::fullName, (a, b) -> a))
                : Map.of();

        Map<Long, JobPostingResponse> postingMap = Map.of(
                application.getJobPostingId(),
                safeGetPosting(application.getJobPostingId())
        );

        return toResponse(application, sourceMap, reasonMap, userMap, postingMap);
    }

    /** Tên vị trí cho nội dung thông báo; không lấy được thì null (thông báo bỏ phần tên vị trí). */
    private String jobTitleOf(Application application) {
        try {
            return recruitmentServiceClient.getPostingById(application.getJobPostingId()).title();
        } catch (Exception e) {
            // Xử lý sự kiện (ứng viên nhận thư mời, xoá dữ liệu…) không có người dùng nên API nội bộ từ chối;
            // tin đang tuyển vẫn đọc được tên qua API công khai.
            try {
                return recruitmentServiceClient.getPublicPosting(application.getJobPostingId()).title();
            } catch (Exception ignored) {
                return null;
            }
        }
    }

    private JobPostingResponse safeGetPosting(Long jobPostingId) {
        try {
            return recruitmentServiceClient.getPostingById(jobPostingId);
        } catch (Exception e) {
            // Ứng viên không đọc được tin đã đóng / tạm dừng → lấy riêng tên vị trí.
            try {
                JobPostingResponse published = recruitmentServiceClient.getPublishedTitle(jobPostingId);
                if (published != null) return published;
            } catch (Exception ignored) {
                // Không có tên thì dùng tên dự phòng bên dưới.
            }
            return new JobPostingResponse(jobPostingId, null, null, "Tin tuyển dụng #" + jobPostingId, null, null);
        }
    }

    private ApplicationResponse toResponse(
            Application a,
            Map<Long, String> sourceMap,
            Map<Long, String> reasonMap,
            Map<Long, String> userMap,
            Map<Long, JobPostingResponse> postingMap) {

        JobPostingResponse posting = postingMap.get(a.getJobPostingId());
        String jobTitle = posting != null && posting.title() != null ? posting.title() : "Tin tuyển dụng #" + a.getJobPostingId();

        return new ApplicationResponse(
                a.getId(),
                a.getCandidateId(),
                a.getCandidateNameSnapshot(),
                a.getJobPostingId(),
                jobTitle,
                a.getDepartmentId(),
                posting != null ? posting.departmentName() : null,
                a.getRecruitmentSourceId(),
                sourceMap.getOrDefault(a.getRecruitmentSourceId(), "N/A"),
                a.getAssignedRecruiterId(),
                a.getAssignedRecruiterId() == null ? null : userMap.get(a.getAssignedRecruiterId()),
                a.getResumeUrl(),
                a.getCurrentStageId(),
                shownAsWithdrawn(a) ? WITHDRAWN_STAGE_NAME : a.getCurrentStageName(),
                a.getCurrentStageOrder(),
                shownAsWithdrawn(a) ? STAGE_TYPE_WITHDRAWN : a.getCurrentStageType(),
                a.getRejectionReasonId(),
                a.getClosedReason() != null ? CLOSED_REASON_LABEL.get(a.getClosedReason())
                        : a.getRejectionReasonId() == null ? null : reasonMap.get(a.getRejectionReasonId()),
                a.getNote(),
                a.getAppliedAt(),
                a.getHiredAt(),
                a.getAiScore(),
                a.getAiTier(),
                a.getAiStatus(),
                a.getAiInjectionDetected(),
                a.getClosedReason()
        );
    }

    public ApplicationSummaryResponse getSummaryById(Long id, CurrentUser actor) {
        Application application = findById(id);
        authorizeApplication(actor, application);
        return new ApplicationSummaryResponse(
                application.getId(),
                application.getCandidateId(),
                application.getCandidateNameSnapshot(),
                application.getCandidateEmailSnapshot(),
                application.getJobPostingId(),
                application.getPipelineId(),
                application.getDepartmentId(),
                application.getAssignedRecruiterId(),
                application.getCurrentStageOrder(),
                application.getCurrentStageType(),
                application.getCurrentStageName(),
                application.getAppliedAt(),
                application.getResumeUrl()
        );
    }

    /**
     * Tạo đơn ứng tuyển, dùng chung cho ứng viên tự nộp và HR thêm hộ. Hai nhánh khác nhau ở: có cần đồng ý
     * xử lý dữ liệu không, ai là ứng viên, và CV nào được dùng. Các kiểm tra trùng đơn / đã nhận việc chạy
     * trước khi gọi masterdata để lỗi nghiệp vụ trả về nhanh, không tốn lời gọi sang service khác.
     */
    @Transactional
    public ApplicationResponse create(CurrentUser actor, ApplicationCreateRequest req) {
        boolean candidateSelfApply = AuthorizationPolicy.roleOf(actor) == AuthorizationPolicy.Role.CANDIDATE;
        Long effectiveCandidateId;
        Long effectiveAssignedRecruiterId;
        if (candidateSelfApply) {
            if (!Boolean.TRUE.equals(req.consentAccepted())) {
                throw new BusinessException("Bạn cần đồng ý cho doanh nghiệp xử lý dữ liệu cá nhân trước khi nộp hồ sơ");
            }
            effectiveCandidateId = resolveCandidateId(actor.userId());
            effectiveAssignedRecruiterId = null;
        } else {
            AuthorizationPolicy.requireHr(actor);
            if (req.candidateId() == null) {
                throw new BusinessException("Vui lòng chọn ứng viên");
            }
            effectiveCandidateId = req.candidateId();
            effectiveAssignedRecruiterId = req.assignedRecruiterId();
        }
        CandidateSummaryResponse candidate = fetchCandidate(effectiveCandidateId);

        JobPostingResponse posting = fetchPosting(req.jobPostingId());
        if (!"OPEN".equals(posting.status())) {
            throw new BusinessException("Chỉ ứng tuyển được vào tin tuyển dụng đang mở");
        }

        var existing = applicationRepository.findFirstByCandidateIdAndJobPostingIdAndDeletedAtIsNull(
                effectiveCandidateId, req.jobPostingId());
        if (existing.isPresent()) {
            // Đã rút đơn thì không nộp lại cùng việc — nói rõ lý do thay vì báo "đã nộp rồi".
            if (CLOSED_WITHDRAWN.equals(existing.get().getClosedReason())) {
                throw new BusinessException(candidateSelfApply
                        ? "Bạn đã rút đơn ứng tuyển vị trí này nên không thể nộp lại"
                        : "Ứng viên đã rút đơn ứng tuyển vị trí này nên không thể nộp lại");
            }
            throw new BusinessException(candidateSelfApply
                    ? "Bạn đã ứng tuyển vị trí này rồi"
                    : "Ứng viên này đã nộp hồ sơ vào tin tuyển dụng này rồi");
        }
        // Đã nhận việc (có đơn ở giai đoạn Đã tuyển) thì không ứng tuyển thêm.
        if (applicationRepository.existsByCandidateIdAndCurrentStageTypeAndDeletedAtIsNull(
                effectiveCandidateId, STAGE_TYPE_HIRED)) {
            throw new BusinessException(candidateSelfApply
                    ? "Bạn đã nhận việc tại công ty nên không thể ứng tuyển thêm vị trí khác"
                    : "Ứng viên đã nhận việc tại công ty nên không thể thêm vào tin tuyển dụng khác");
        }

        validateRecruitmentSource(req.recruitmentSourceId());
        if (effectiveAssignedRecruiterId != null) {
            validateAssignedRecruiter(effectiveAssignedRecruiterId);
        }

        // Ứng viên tự nộp được gửi kèm "CV khác" cho riêng đơn này (26/11/2026), nhưng chỉ nhận file nằm trong
        // thư mục lưu trữ của chính ứng viên đó (candidates/{id}/) — không cho trỏ tới file của người khác.
        String resumeUrl = candidateSelfApply
                ? (isOwnResume(req.resumeUrl(), candidate.id()) ? req.resumeUrl() : candidate.cvFileUrl())
                : (req.resumeUrl() != null ? req.resumeUrl() : candidate.cvFileUrl());
        if (resumeUrl == null) {
            throw new BusinessException("Ứng viên chưa có CV, vui lòng tải CV lên trước khi ứng tuyển");
        }

        PipelineResponse pipeline = masterDataServiceClient.getPipelineById(posting.pipelineId());
        PipelineStageResponse firstStage = pipeline.stages().stream()
                .min(Comparator.comparing(PipelineStageResponse::stageOrder))
                .orElseThrow(() -> new BusinessException("Quy trình tuyển dụng chưa có giai đoạn nào"));

        Application application = applicationRepository.save(Application.builder()
                .candidateId(candidate.id())
                .candidateNameSnapshot(candidate.fullName())
                .candidateEmailSnapshot(candidate.email())
                .jobPostingId(req.jobPostingId())
                .pipelineId(posting.pipelineId())
                .departmentId(requirePostingDepartment(posting))
                .recruitmentSourceId(req.recruitmentSourceId())
                .assignedRecruiterId(effectiveAssignedRecruiterId)
                .resumeUrl(resumeUrl)
                .currentStageId(firstStage.id())
                .currentStageName(firstStage.name())
                .currentStageOrder(firstStage.stageOrder())
                .currentStageType(firstStage.stageType())
                .note(req.note())
                .consentAt(candidateSelfApply ? LocalDateTime.now() : null)
                .build());

        saveHistory(application, null, firstStage.name(),
                candidateSelfApply ? "Ứng tuyển vào vị trí" : "Được thêm vào tin tuyển dụng", actor.userId());

        eventPublisher.publishApplicationCreated(
                req.jobPostingId(), application.getId(),
                application.getCandidateId(), application.getAssignedRecruiterId(), application.getCandidateNameSnapshot(),
                posting.title(), candidateSelfApply ? actor.userId() : null);

        return getById(actor, application.getId());
    }

    @Transactional
    public CandidateApplicationResponse createForCandidate(
            CurrentUser actor, ApplicationCreateRequest request) {
        AuthorizationPolicy.requireCandidate(actor);
        ApplicationResponse created = create(actor, request);
        return getMyApplication(actor, created.id());
    }

    @Transactional
    public ApplicationResponse advanceStage(Long id, Long actorUserId, ApplicationAdvanceStageRequest req) {
        return buildDetailedResponse(true, applyAdvanceStage(id, actorUserId, req));
    }

    /**
     * Stage transition without the response enrichment. Callers outside an HTTP request (event
     * listeners) must use this method: {@link #buildDetailedResponse} resolves internal user names
     * through Feign, which has no trusted identity to forward when there is no inbound request.
     */
    @Transactional
    public Application applyAdvanceStage(Long id, Long actorUserId, ApplicationAdvanceStageRequest req) {
        Application application = findById(id);
        ensureNotTerminal(application);

        PipelineResponse pipeline = masterDataServiceClient.getPipelineById(
                resolvePipelineId(application));

        // Chỉ tiến từng bước theo stageOrder; muốn loại thì dùng reject, không nhảy cóc tới bước cuối.
        int nextOrder = application.getCurrentStageOrder() + 1;
        PipelineStageResponse nextStage = pipeline.stages().stream()
                .filter(s -> s.stageOrder().equals(nextOrder))
                .findFirst()
                .orElseThrow(() -> new BusinessException("Đây đã là giai đoạn cuối cùng của quy trình tuyển dụng"));

        String previousStageName = application.getCurrentStageName();

        application.setCurrentStageId(nextStage.id());
        application.setCurrentStageName(nextStage.name());
        application.setCurrentStageOrder(nextStage.stageOrder());
        application.setCurrentStageType(nextStage.stageType());
        if (STAGE_TYPE_HIRED.equals(nextStage.stageType())) {
            application.setHiredAt(LocalDateTime.now());
        }
        applicationRepository.save(application);

        saveHistory(application, previousStageName, nextStage.name(), req.note(), actorUserId);
        eventPublisher.publishApplicationStatusChanged(
                application.getId(), application.getJobPostingId(),
                application.getCandidateId(), application.getAssignedRecruiterId(),
                previousStageName, nextStage.name(), nextStage.stageType(), null, jobTitleOf(application));
        auditEventPublisher.publish(actorUserId, "APPLICATION_STAGE_CHANGED", "APPLICATION", application.getId(),
                previousStageName + " → " + nextStage.name());

        return application;
    }

    @Transactional
    public ApplicationResponse reject(Long id, Long actorUserId, ApplicationRejectRequest req) {
        return buildDetailedResponse(true, applyReject(id, actorUserId, req));
    }

    /** Rejection transition without response enrichment. See {@link #applyAdvanceStage}. */
    @Transactional
    public Application applyReject(Long id, Long actorUserId, ApplicationRejectRequest req) {
        Application application = findById(id);
        ensureNotTerminal(application);

        String reasonName = validateRejectionReason(req.rejectionReasonId());

        PipelineResponse pipeline = masterDataServiceClient.getPipelineById(
                resolvePipelineId(application));

        PipelineStageResponse rejectedStage = pipeline.stages().stream()
                .filter(s -> STAGE_TYPE_REJECTED.equals(s.stageType()))
                .findFirst()
                .orElseThrow(() -> new BusinessException("Quy trình tuyển dụng không có bước Bị loại (REJECTED)"));

        String previousStageName = application.getCurrentStageName();

        application.setCurrentStageId(rejectedStage.id());
        application.setCurrentStageName(rejectedStage.name());
        application.setCurrentStageOrder(rejectedStage.stageOrder());
        application.setCurrentStageType(rejectedStage.stageType());
        application.setRejectionReasonId(req.rejectionReasonId());
        if (req.note() != null) {
            application.setNote(req.note());
        }
        applicationRepository.save(application);

        saveHistory(application, previousStageName, rejectedStage.name(), req.note(), actorUserId);
        eventPublisher.publishApplicationStatusChanged(
                application.getId(), application.getJobPostingId(),
                application.getCandidateId(), application.getAssignedRecruiterId(),
                previousStageName, rejectedStage.name(), rejectedStage.stageType(), null, jobTitleOf(application),
                reasonName);
        auditEventPublisher.publish(actorUserId, "APPLICATION_REJECTED", "APPLICATION", application.getId(),
                "Từ chối hồ sơ: " + req.note());

        // Talent Pool: đưa ứng viên vào pool kèm tag lý do — best-effort, không chặn luồng reject chính
        try {
            candidateServiceClient.markPool(application.getCandidateId(), Map.of("tag", reasonName));
        } catch (Exception e) {
            // bỏ qua — Talent Pool là tính năng phụ trợ, không được làm fail thao tác reject
        }

        return application;
    }

    @Transactional
    public ApplicationResponse assignRecruiter(Long id, Long actorUserId, Long assignedRecruiterId) {
        Application application = findById(id);
        validateAssignedRecruiter(assignedRecruiterId);

        application.setAssignedRecruiterId(assignedRecruiterId);
        applicationRepository.save(application);

        auditEventPublisher.publish(actorUserId, "APPLICATION_RECRUITER_ASSIGNED", "APPLICATION",
                application.getId(), null);

        return buildDetailedResponse(true, application);
    }

    // Thao tác hàng loạt: mỗi id chạy độc lập (xem runBulk) và vẫn qua đủ kiểm tra như thao tác đơn lẻ,
    // ví dụ bulkAdvanceStage vẫn đòi có đánh giá trước khi sang giai đoạn Thư mời.
    @Transactional
    public BulkOperationResponse bulkAdvanceStage(Long actorUserId, BulkAdvanceStageRequest req) {
        return runBulk(req.ids(), id -> {
            requireEvaluationBeforeOffer(id);
            advanceStage(id, actorUserId, new ApplicationAdvanceStageRequest(req.note()));
        });
    }

    @Transactional
    public BulkOperationResponse bulkReject(Long actorUserId, BulkRejectRequest req) {
        return runBulk(req.ids(), id ->
                reject(id, actorUserId, new ApplicationRejectRequest(req.rejectionReasonId(), req.note())));
    }

    @Transactional
    public BulkOperationResponse bulkAssignRecruiter(Long actorUserId, BulkAssignRecruiterRequest req) {
        return runBulk(req.ids(), id -> assignRecruiter(id, actorUserId, req.assignedRecruiterId()));
    }

    /** Chạy 1 thao tác cho từng id độc lập; lỗi ở 1 id không chặn các id còn lại. */
    private BulkOperationResponse runBulk(List<Long> ids, java.util.function.Consumer<Long> action) {
        List<Long> succeeded = new java.util.ArrayList<>();
        Map<Long, String> failed = new java.util.LinkedHashMap<>();
        for (Long id : ids) {
            try {
                action.accept(id);
                succeeded.add(id);
            } catch (BusinessException e) {
                failed.put(id, e.getMessage());
            }
        }
        return new BulkOperationResponse(succeeded, failed);
    }

    @Transactional
    public void softDelete(Long id, Long actorUserId) {
        Application application = findById(id);
        if (STAGE_TYPE_HIRED.equals(application.getCurrentStageType())) {
            throw new BusinessException("Không thể xóa hồ sơ đã tuyển dụng thành công");
        }
        application.setDeletedAt(LocalDateTime.now());
        applicationRepository.save(application);
        auditEventPublisher.publish(actorUserId, "APPLICATION_DELETED", "APPLICATION", id, null);
    }

    public List<ApplicationHistoryResponse> getHistory(Long id) {
        Application application = findById(id);
        Map<Long, String> userMap = authServiceClient.getUsers(null).stream()
                .collect(Collectors.toMap(UserSummaryResponse::id, UserSummaryResponse::fullName, (a, b) -> a));

        // The name map only contains internal staff. The remaining actor a history row can carry is
        // the owning candidate (self-apply, offer accept/decline), so fall back to that snapshot
        // instead of exposing a candidate directory to every internal role.
        String candidateName = application.getCandidateNameSnapshot() != null
                ? application.getCandidateNameSnapshot() : "N/A";

        return historyRepository.findByApplicationIdOrderByChangedAtAsc(application.getId()).stream()
                .map(h -> new ApplicationHistoryResponse(
                        h.getId(), h.getFromStageName(), h.getToStageName(), h.getNote(),
                        h.getChangedByUserId(),
                        userMap.getOrDefault(h.getChangedByUserId(), candidateName), h.getChangedAt()))
                .toList();
    }

    public List<ApplicationCommentResponse> getComments(Long id) {
        Application application = findById(id);
        Map<Long, String> userMap = authServiceClient.getUsers(null).stream()
                .collect(Collectors.toMap(UserSummaryResponse::id, UserSummaryResponse::fullName, (a, b) -> a));

        return commentRepository.findByApplicationIdOrderByCreatedAtAsc(application.getId()).stream()
                .map(c -> new ApplicationCommentResponse(
                        c.getId(), c.getContent(), c.getAuthorUserId(),
                        userMap.getOrDefault(c.getAuthorUserId(), "N/A"), c.getCreatedAt()))
                .toList();
    }

    @Transactional
    public ApplicationCommentResponse addComment(Long id, Long actorUserId, String content) {
        Application application = findById(id);
        List<UserSummaryResponse> users = authServiceClient.getUsers(null);
        Map<Long, String> userMap = users.stream()
                .collect(Collectors.toMap(UserSummaryResponse::id, UserSummaryResponse::fullName, (a, b) -> a));

        ApplicationComment saved = commentRepository.save(ApplicationComment.builder()
                .application(application)
                .authorUserId(actorUserId)
                .content(content)
                .build());

        // @mention: khớp theo tên đầy đủ của user trong công ty, xuất hiện dạng "@Họ Tên" trong nội dung
        String authorName = userMap.getOrDefault(actorUserId, "Người dùng");
        String excerpt = content.length() > 140 ? content.substring(0, 140) + "..." : content;
        for (UserSummaryResponse u : users) {
            if (u.id().equals(actorUserId) || u.fullName() == null) continue;
            if (content.contains("@" + u.fullName())) {
                eventPublisher.publishCommentMention(
                        application.getId(), u.id(), actorUserId, authorName, excerpt);
            }
        }

        return new ApplicationCommentResponse(saved.getId(), saved.getContent(), actorUserId, authorName, saved.getCreatedAt());
    }

    private void ensureNotTerminal(Application application) {
        if (STAGE_TYPE_HIRED.equals(application.getCurrentStageType())
                || STAGE_TYPE_REJECTED.equals(application.getCurrentStageType())) {
            throw new BusinessException("Hồ sơ đã kết thúc quy trình tuyển dụng, không thể cập nhật thêm");
        }
    }

    private static boolean isOwnResume(String url, Long candidateId) {
        return url != null && !url.isBlank() && candidateId != null
                && url.contains("/candidates/" + candidateId + "/") && !url.contains("..");
    }

    private CandidateSummaryResponse fetchCandidate(Long candidateId) {
        try {
            return candidateServiceClient.getCandidateSummary(candidateId);
        } catch (Exception e) {
            throw new BusinessException("Không tìm thấy ứng viên");
        }
    }

    private JobPostingResponse fetchPosting(Long jobPostingId) {
        try {
            return recruitmentServiceClient.getPostingById(jobPostingId);
        } catch (Exception e) {
            throw new BusinessException("Không tìm thấy tin tuyển dụng");
        }
    }

    private void validateRecruitmentSource(Long id) {
        boolean valid = masterDataServiceClient.getRecruitmentSources().stream().anyMatch(s -> s.id().equals(id));
        if (!valid) throw new BusinessException("Nguồn tuyển dụng không hợp lệ");
    }

    private String validateRejectionReason(Long id) {
        return masterDataServiceClient.getRejectionReasons().stream()
                .filter(r -> r.id().equals(id))
                .map(CatalogItemResponse::name)
                .findFirst()
                .orElseThrow(() -> new BusinessException("Lý do từ chối không hợp lệ"));
    }

    private void validateAssignedRecruiter(Long id) {
        boolean valid = authServiceClient.getUsers("RECRUITER").stream().anyMatch(u -> u.id().equals(id));
        if (!valid) throw new BusinessException("Người phụ trách không phải Recruiter hợp lệ");
    }

    private void saveHistory(Application application, String fromStageName, String toStageName, String note, Long actorUserId) {
        historyRepository.save(ApplicationHistory.builder()
                .application(application)
                .fromStageName(fromStageName)
                .toStageName(toStageName)
                .note(note)
                .changedByUserId(actorUserId)
                .build());
    }

    private Map<Long, String> buildMap(List<CatalogItemResponse> items) {
        if (items == null) return Map.of();
        return items.stream().collect(Collectors.toMap(
                CatalogItemResponse::id,
                CatalogItemResponse::name,
                (a, b) -> a));
    }

    private Application findById(Long id) {
        return applicationRepository.findByIdAndDeletedAtIsNull(id)
                .orElseThrow(() -> new BusinessException("Không tìm thấy hồ sơ ứng tuyển"));
    }

    private CandidateApplicationResponse toCandidateResponse(
            Application application) {
        JobPostingResponse posting = safeGetPosting(application.getJobPostingId());
        Map<Long, String> reasonMap = application.getRejectionReasonId() == null
                ? Map.of()
                : buildMap(masterDataServiceClient.getRejectionReasons());
        return new CandidateApplicationResponse(
                application.getId(),
                application.getJobPostingId(),
                posting.title(),
                application.getDepartmentId(),
                posting.departmentName(),
                shownAsWithdrawn(application) ? WITHDRAWN_STAGE_NAME : application.getCurrentStageName(),
                application.getCurrentStageOrder(),
                shownAsWithdrawn(application) ? STAGE_TYPE_WITHDRAWN : application.getCurrentStageType(),
                application.getClosedReason() != null ? CLOSED_REASON_LABEL.get(application.getClosedReason())
                        : application.getRejectionReasonId() == null
                        ? null : reasonMap.get(application.getRejectionReasonId()),
                application.getAppliedAt(),
                application.getHiredAt(),
                application.getResumeUrl(),
                recruiterNameOf(application.getAssignedRecruiterId()));
    }

    /** Tên chuyên viên phụ trách cho trang đơn của ứng viên; lỗi gọi auth-service thì bỏ qua (khối hiện "Bộ phận tuyển dụng"). */
    private String recruiterNameOf(Long recruiterId) {
        if (recruiterId == null) return null;
        try {
            return authServiceClient.getUsers(null).stream()
                    .filter(u -> recruiterId.equals(u.id()))
                    .map(UserSummaryResponse::fullName)
                    .findFirst().orElse(null);
        } catch (Exception e) {
            return null;
        }
    }

    public void requireAccess(Long id, CurrentUser actor) {
        authorizeApplication(actor, findById(id));
    }

    public Set<Long> getAccessibleCandidateIds(CurrentUser actor) {
        AuthorizationPolicy.requireInternal(actor);
        AuthorizationPolicy.Role role = AuthorizationPolicy.roleOf(actor);
        // COMPANY_ADMIN va HR (RECRUITER) deu tiep can duoc toan bo ung vien cua cong ty.
        if (role == AuthorizationPolicy.Role.COMPANY_ADMIN
                || role == AuthorizationPolicy.Role.RECRUITER) {
            return applicationRepository.findByDeletedAtIsNullOrderByCreatedAtDesc().stream()
                    .map(Application::getCandidateId)
                    .collect(Collectors.toSet());
        }

        Specification<Application> spec = ApplicationSpecifications.build(
                null, null, null, null, null, null, null, null,
                actor.departmentId(), null, true);
        return applicationRepository.findAll(spec).stream()
                .map(Application::getCandidateId)
                .collect(Collectors.toSet());
    }

    private void authorizeApplication(CurrentUser actor, Application application) {
        AuthorizationPolicy.Role role = AuthorizationPolicy.roleOf(actor);
        if (role == AuthorizationPolicy.Role.SYSTEM) {
            return;
        }
        if (role == AuthorizationPolicy.Role.CANDIDATE) {
            Long ownCandidateId = resolveCandidateId(actor.userId());
            if (!ownCandidateId.equals(application.getCandidateId())) {
                throw new org.springframework.security.access.AccessDeniedException(
                        "Ứng viên không được truy cập hồ sơ ứng tuyển của người khác");
            }
            return;
        }

        AuthorizationPolicy.requireInternal(actor);
        AuthorizationPolicy.requireCanAccessApplication(
                actor, null, application.getDepartmentId(), application.getAssignedRecruiterId());
    }

    private Long requirePostingDepartment(JobPostingResponse posting) {
        if (posting.departmentId() == null) {
            throw new BusinessException("Tin tuyển dụng chưa được gắn phòng ban");
        }
        return posting.departmentId();
    }

    private Long resolvePipelineId(Application application) {
        if (application.getPipelineId() != null) {
            return application.getPipelineId();
        }
        return fetchPosting(application.getJobPostingId()).pipelineId();
    }

    private Long resolveCandidateId(Long userId) {
        try {
            return candidateServiceClient.getByUserId(userId).id();
        } catch (Exception exception) {
            throw new BusinessException("Không tìm thấy hồ sơ ứng viên gắn với tài khoản");
        }
    }

}
