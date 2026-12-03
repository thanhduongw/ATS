package iuh.fit.se.interview.interview;

import iuh.fit.se.interview.client.ApplicationServiceClient;
import iuh.fit.se.interview.client.AuthServiceClient;
import iuh.fit.se.interview.client.CandidateServiceClient;
import iuh.fit.se.interview.client.MasterDataServiceClient;
import iuh.fit.se.interview.client.dto.*;
import iuh.fit.se.interview.common.AccessGuard;
import iuh.fit.se.interview.evaluation.InterviewEvaluation;
import iuh.fit.se.interview.evaluation.InterviewEvaluationRepository;
import iuh.fit.se.interview.event.InterviewCancelledEvent;
import iuh.fit.se.interview.event.InterviewCandidateDeclinedEvent;
import iuh.fit.se.interview.event.InterviewEventPublisher;
import iuh.fit.se.interview.exception.BusinessException;
import iuh.fit.se.interview.interview.dto.InterviewBulkScheduleItem;
import iuh.fit.se.interview.interview.dto.InterviewBulkScheduleRequest;
import iuh.fit.se.interview.interview.dto.InterviewCreateRequest;
import iuh.fit.se.interview.interview.dto.InterviewHmRejectRequest;
import iuh.fit.se.interview.interview.dto.InterviewUpdateRequest;
import iuh.fit.se.interview.interview.dto.CandidateInterviewResponse;
import iuh.fit.se.interview.interview.dto.InterviewResponse;
import iuh.fit.se.interview.interview.dto.InterviewerSummary;
import iuh.fit.se.interview.scheduling.InterviewSlot;
import iuh.fit.se.interview.scheduling.InterviewSlotRepository;
import iuh.fit.se.interview.scheduling.InterviewSlotStatus;
import iuh.fit.se.interview.security.AuthorizationPolicy;
import iuh.fit.se.interview.security.CurrentUser;
import lombok.RequiredArgsConstructor;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.stream.Collectors;

@Service
@RequiredArgsConstructor
public class InterviewService {

    private static final String CV_SCREENING = "CV_SCREENING";
    private static final String STAGE_REJECTED = "REJECTED";
    private static final String STAGE_HIRED = "HIRED";

    private final InterviewRepository interviewRepository;
    private final InterviewEvaluationRepository evaluationRepository;
    private final InterviewSlotRepository slotRepository;
    private final ApplicationServiceClient applicationServiceClient;
    private final MasterDataServiceClient masterDataServiceClient;
    private final AuthServiceClient authServiceClient;
    private final CandidateServiceClient candidateServiceClient;
    private final InterviewEventPublisher eventPublisher;
    private final IcsService icsService;

    public List<InterviewResponse> getAll(
            CurrentUser actor, Long applicationId, Long jobPostingId,
            Long interviewerId, InterviewStatus status, LocalDateTime fromDate, LocalDateTime toDate) {

        List<Interview> interviews;

        AuthorizationPolicy.Role role = AuthorizationPolicy.roleOf(actor);
        if (role == AuthorizationPolicy.Role.CANDIDATE) {
            long candidateId = resolveCandidateId(actor.userId());
            interviews = interviewRepository
                    .findByCandidateIdOrderByScheduledAtDesc(candidateId);
        } else if (role == AuthorizationPolicy.Role.HIRING_MANAGER) {
            interviews = interviewRepository.findForHiringManager(actor.departmentId(), actor.userId());
        } else if (role == AuthorizationPolicy.Role.COMPANY_ADMIN
                || role == AuthorizationPolicy.Role.RECRUITER) {
            // HR (RECRUITER) phu trach tuyen dung toan cong ty nen xem duoc moi lich phong van.
            if (jobPostingId != null) {
                interviews = interviewRepository.findByJobPostingIdOrderByScheduledAtDesc(jobPostingId);
            } else if (applicationId != null) {
                interviews = interviewRepository.findByApplicationIdOrderByScheduledAtDesc(applicationId);
            } else {
                interviews = interviewRepository.findAllByOrderByScheduledAtDesc();
            }
        } else {
            throw new AccessDeniedException("Bạn không có quyền xem lịch phỏng vấn");
        }

        if (applicationId != null) {
            interviews = interviews.stream().filter(i -> i.getApplicationId().equals(applicationId)).toList();
        }
        if (jobPostingId != null) {
            interviews = interviews.stream().filter(i -> i.getJobPostingId().equals(jobPostingId)).toList();
        }
        if (interviewerId != null) {
            interviews = interviews.stream()
                    .filter(i -> i.getInterviewers().stream()
                            .anyMatch(iv -> iv.getInterviewerId().equals(interviewerId)))
                    .toList();
        }
        if (status != null) {
            interviews = interviews.stream().filter(i -> i.getStatus() == status).toList();
        }
        if (fromDate != null) {
            interviews = interviews.stream().filter(i -> !i.getScheduledAt().isBefore(fromDate)).toList();
        }
        if (toDate != null) {
            interviews = interviews.stream().filter(i -> !i.getScheduledAt().isAfter(toDate)).toList();
        }

        return interviews.stream()
                .map(this::toResponse)
                .toList();
    }

    public InterviewResponse getById(CurrentUser actor, Long id) {
        Interview interview = findById(id);
        assertCanView(interview, actor);
        return toResponse(interview);
    }

    public List<CandidateInterviewResponse> getMyInterviews(CurrentUser actor) {
        AuthorizationPolicy.requireCandidate(actor);
        long candidateId = resolveCandidateId(actor.userId());
        return interviewRepository.findByCandidateIdOrderByScheduledAtDesc(candidateId).stream()
                .filter(this::visibleToCandidate)
                .map(this::toCandidateResponse)
                .toList();
    }

    public CandidateInterviewResponse getMyInterview(
            CurrentUser actor, Long id) {
        AuthorizationPolicy.requireCandidate(actor);
        Interview interview = findById(id);
        long candidateId = resolveCandidateId(actor.userId());
        if (!Objects.equals(interview.getCandidateId(), candidateId)) {
            throw new AccessDeniedException("Đây không phải lịch phỏng vấn của bạn");
        }
        if (!visibleToCandidate(interview)) {
            throw new AccessDeniedException("Lịch phỏng vấn này chưa được công bố");
        }
        return toCandidateResponse(interview);
    }

    public String generateIcs(CurrentUser actor, Long id) {
        Interview interview = findById(id);
        assertCanView(interview, actor);
        return icsService.generate(interview, resolveWorkLocationName(interview.getWorkLocationId()));
    }



    /**
     * HR tạo một buổi phỏng vấn. Trạng thái ban đầu SCHEDULED = chờ phòng ban xác nhận giờ; ứng viên
     * chỉ được báo sau khi phòng ban chốt (HM_CONFIRMED). Riêng khi người tạo cũng là người phỏng vấn thì
     * coi như đã chốt ngay, bỏ qua bước chờ.
     */
    @Transactional
    public InterviewResponse create(CurrentUser actor, InterviewCreateRequest req) {
        AuthorizationPolicy.requireHr(actor);
        ApplicationSummaryResponse application = fetchApplication(req.applicationId());

        if (STAGE_REJECTED.equals(application.currentStageType())
                || STAGE_HIRED.equals(application.currentStageType())) {
            throw new BusinessException("Không thể lên lịch cho hồ sơ đã kết thúc");
        }

        PipelineResponse pipeline = masterDataServiceClient.getPipelineById(application.pipelineId());

        PipelineStageResponse cvScreeningStage = pipeline.stages().stream()
                .filter(s -> CV_SCREENING.equals(s.stageType()))
                .findFirst()
                .orElseThrow(() -> new BusinessException("Quy trình tuyển dụng không có giai đoạn Sàng lọc CV"));

        if (application.currentStageOrder() == null
                || application.currentStageOrder() <= cvScreeningStage.stageOrder()) {
            throw new BusinessException("Chỉ lên lịch phỏng vấn khi hồ sơ đã vượt qua giai đoạn Sàng lọc CV");
        }

        if (req.format() == InterviewFormat.ONLINE
                && (req.meetingLink() == null || req.meetingLink().isBlank())) {
            throw new BusinessException("Phỏng vấn trực tuyến cần nhập đường dẫn họp");
        }
        if (req.format() == InterviewFormat.OFFLINE && req.workLocationId() == null) {
            throw new BusinessException("Phỏng vấn trực tiếp cần chọn địa điểm");
        }
        if (req.workLocationId() != null) {
            validateWorkLocation(req.workLocationId());
        }

        // Người phỏng vấn: Đại diện phòng ban hoặc Chuyên viên tuyển dụng đang hoạt động (docs/UI R18, R21).
        List<UserSummaryResponse> interviewerPool = allowedInterviewers();
        Map<Long, String> interviewerNameMap = interviewerPool == null
                ? Map.of()
                : interviewerPool.stream()
                .collect(Collectors.toMap(UserSummaryResponse::id, UserSummaryResponse::fullName, (a, b) -> a));

        requireInterviewers(req.interviewerIds(), application.departmentId(), interviewerPool);

        Interview interview = Interview.builder()
                .applicationId(req.applicationId())
                .jobPostingId(application.jobPostingId())
                .departmentId(application.departmentId())
                .assignedRecruiterId(application.assignedRecruiterId())
                .candidateId(application.candidateId())
                .candidateNameSnapshot(application.candidateName())
                .scheduledAt(req.scheduledAt())
                .durationMinutes(req.durationMinutes())
                .format(req.format())
                .workLocationId(req.workLocationId())
                .meetingLink(req.meetingLink())
                .note(req.note())
                .status(InterviewStatus.SCHEDULED)
                .build();

        req.interviewerIds().forEach(interviewerId ->
                interview.getInterviewers().add(InterviewInterviewer.builder()
                        .interview(interview)
                        .interviewerId(interviewerId)
                        .interviewerNameSnapshot(interviewerNameMap.get(interviewerId))
                        .build()));

        // Người tạo lịch cũng là người phỏng vấn thì coi như đã xác nhận giờ — không bắt tự xác nhận lại.
        boolean creatorInterviews = req.interviewerIds().contains(actor.userId());
        if (creatorInterviews) {
            markHmConfirmed(interview);
        }

        Interview saved = interviewRepository.save(interview);

        // Placeholder evaluation rows
        req.interviewerIds().forEach(interviewerId ->
                evaluationRepository.save(InterviewEvaluation.builder()
                        .interview(saved)
                        .applicationId(saved.getApplicationId())
                        .interviewerId(interviewerId)
                        .build()));

        if (req.replaceInterviewId() != null) {
            closeReplacedInterview(req.replaceInterviewId(), saved);
        }

        eventPublisher.publishInterviewScheduled(
                saved.getId(), saved.getApplicationId(), saved.getScheduledAt());
        if (creatorInterviews) {
            eventPublisher.publishInterviewHmConfirmed(
                    saved.getId(), saved.getApplicationId(),
                    saved.getScheduledAt(), saved.getCandidateNameSnapshot());
        }

        return toResponse(saved);
    }

    /** Lịch thay thế đóng buổi cũ (ứng viên xin dời hoặc buổi còn huỷ được) của cùng hồ sơ. */
    private void closeReplacedInterview(Long replacedId, Interview replacement) {
        Interview old = interviewRepository.findById(replacedId).orElse(null);
        if (old == null || old.getId().equals(replacement.getId())
                || !Objects.equals(old.getApplicationId(), replacement.getApplicationId())) {
            throw new BusinessException("Buổi phỏng vấn cần thay thế không hợp lệ");
        }
        if (old.getStatus() == InterviewStatus.CANDIDATE_DECLINED
                || InterviewStatus.CANCELLABLE.contains(old.getStatus())) {
            old.setStatus(InterviewStatus.CANCELLED);
            interviewRepository.save(old);
        }
    }

    /**
     * Xếp lịch hàng loạt cho nhiều hồ sơ ứng tuyển với cùng người phỏng vấn / hình thức.
     * Các khung giờ được chia nối tiếp nhau theo {@code durationMinutesPerPerson}, bắt đầu từ
     * {@code startTime}; nếu một khung giờ trùng với lịch đã có của bất kỳ người phỏng vấn nào
     * (kể cả các khung vừa xếp trong cùng lượt này), hệ thống tự động dời sang khung giờ rảnh
     * kế tiếp thay vì tạo lịch trùng.
     */
    @Transactional
    public List<InterviewBulkScheduleItem> bulkSchedule(
            CurrentUser actor, InterviewBulkScheduleRequest req) {

        AuthorizationPolicy.requireHr(actor);

        if (req.format() == InterviewFormat.ONLINE
                && (req.meetingLink() == null || req.meetingLink().isBlank())) {
            throw new BusinessException("Phỏng vấn trực tuyến cần nhập đường dẫn họp");
        }
        if (req.format() == InterviewFormat.OFFLINE && req.workLocationId() == null) {
            throw new BusinessException("Phỏng vấn trực tiếp cần chọn địa điểm");
        }
        if (req.workLocationId() != null) {
            validateWorkLocation(req.workLocationId());
        }

        // Người phỏng vấn: Đại diện phòng ban hoặc Chuyên viên tuyển dụng đang hoạt động (docs/UI R18, R21).
        List<UserSummaryResponse> interviewerPool = allowedInterviewers();
        Map<Long, String> interviewerNameMap = interviewerPool == null
                ? Map.of()
                : interviewerPool.stream()
                .collect(Collectors.toMap(UserSummaryResponse::id, UserSummaryResponse::fullName, (a, b) -> a));

        boolean allValid = req.interviewerIds().stream().allMatch(interviewerNameMap::containsKey);
        if (!allValid) {
            throw new BusinessException(INTERVIEWER_RULE);
        }

        List<Interview> existing = interviewRepository.findByInterviewers_InterviewerIdInAndStatusIn(
                req.interviewerIds(), List.copyOf(InterviewStatus.BLOCKING));

        List<BusyRange> busyRanges = new ArrayList<>(existing.stream()
                .map(i -> new BusyRange(i.getScheduledAt(), i.getScheduledAt().plusMinutes(i.getDurationMinutes())))
                .toList());

        List<InterviewBulkScheduleItem> results = new ArrayList<>();
        List<PendingBatchItem> batch = new ArrayList<>();
        LocalDateTime cursor = req.startTime();
        int durationMinutes = req.durationMinutesPerPerson();

        for (Long applicationId : req.applicationIds()) {
            ApplicationSummaryResponse application = fetchApplication(applicationId);
            requireInterviewers(req.interviewerIds(), application.departmentId(), interviewerPool);

            if (STAGE_REJECTED.equals(application.currentStageType())
                    || STAGE_HIRED.equals(application.currentStageType())) {
                throw new BusinessException(
                        "Hồ sơ của " + application.candidateName() + " đã kết thúc, không thể lên lịch");
            }

            PipelineResponse pipeline = masterDataServiceClient.getPipelineById(application.pipelineId());
            PipelineStageResponse cvScreeningStage = pipeline.stages().stream()
                    .filter(s -> CV_SCREENING.equals(s.stageType()))
                    .findFirst()
                    .orElseThrow(() -> new BusinessException("Quy trình tuyển dụng không có giai đoạn Sàng lọc CV"));
            if (application.currentStageOrder() == null
                    || application.currentStageOrder() <= cvScreeningStage.stageOrder()) {
                throw new BusinessException(
                        "Hồ sơ của " + application.candidateName() + " chưa vượt qua Sàng lọc CV");
            }

            // Thử khung giờ ở con trỏ; nếu trùng lịch của ai thì nhích từng khung cho tới khi rảnh.
            // busyRanges được cộng dồn bên dưới nên các buổi vừa xếp trong lượt này cũng được tính.
            LocalDateTime slotStart = cursor;
            LocalDateTime slotEnd = slotStart.plusMinutes(durationMinutes);
            while (overlapsAny(busyRanges, slotStart, slotEnd)) {
                slotStart = slotStart.plusMinutes(durationMinutes);
                slotEnd = slotStart.plusMinutes(durationMinutes);
            }
            boolean shifted = !slotStart.equals(cursor);

            Interview interview = Interview.builder()
                    .applicationId(applicationId)
                    .jobPostingId(application.jobPostingId())
                    .departmentId(application.departmentId())
                    .assignedRecruiterId(application.assignedRecruiterId())
                    .candidateId(application.candidateId())
                    .candidateNameSnapshot(application.candidateName())
                    .scheduledAt(slotStart)
                    .durationMinutes(durationMinutes)
                    .format(req.format())
                    .workLocationId(req.workLocationId())
                    .meetingLink(req.meetingLink())
                    .note(req.note())
                    .status(InterviewStatus.SCHEDULED)
                    .build();

            req.interviewerIds().forEach(interviewerId ->
                    interview.getInterviewers().add(InterviewInterviewer.builder()
                            .interview(interview)
                            .interviewerId(interviewerId)
                            .interviewerNameSnapshot(interviewerNameMap.get(interviewerId))
                            .build()));

            boolean creatorInterviews = req.interviewerIds().contains(actor.userId());
            if (creatorInterviews) {
                markHmConfirmed(interview);
            }

            Interview saved = interviewRepository.save(interview);

            req.interviewerIds().forEach(interviewerId ->
                    evaluationRepository.save(InterviewEvaluation.builder()
                            .interview(saved)
                            .applicationId(saved.getApplicationId())
                            .interviewerId(interviewerId)
                            .build()));

            eventPublisher.publishInterviewScheduled(
                    saved.getId(), saved.getApplicationId(), saved.getScheduledAt());
            if (creatorInterviews) {
                eventPublisher.publishInterviewHmConfirmed(
                        saved.getId(), saved.getApplicationId(),
                        saved.getScheduledAt(), saved.getCandidateNameSnapshot());
            }

            busyRanges.add(new BusyRange(slotStart, slotEnd));
            batch.add(new PendingBatchItem(saved, shifted));

            cursor = slotEnd;
        }

        // Cả lô mang chung session_id (lấy id buổi đầu tiên) để giao diện gom nhóm được.
        // Trạng thái vẫn độc lập từng buổi — no-show và đánh giá là theo từng ứng viên.
        if (batch.size() > 1) {
            Long sessionId = batch.get(0).interview().getId();
            batch.forEach(p -> p.interview().setSessionId(sessionId));
            interviewRepository.saveAll(batch.stream().map(PendingBatchItem::interview).toList());
        }

        for (PendingBatchItem p : batch) {
            Interview saved = p.interview();
            results.add(new InterviewBulkScheduleItem(
                    saved.getApplicationId(), saved.getCandidateNameSnapshot(),
                    saved.getScheduledAt(), saved.getDurationMinutes(), p.shifted(), toResponse(saved)));
        }

        return results;
    }

    // Hai khoảng giao nhau khi bắt đầu trước lúc kia kết thúc và ngược lại; chạm đầu mút thì không tính là trùng.
    private boolean overlapsAny(List<BusyRange> busyRanges, LocalDateTime start, LocalDateTime end) {
        return busyRanges.stream().anyMatch(b -> start.isBefore(b.end()) && end.isAfter(b.start()));
    }

    private record BusyRange(LocalDateTime start, LocalDateTime end) {}

    private record PendingBatchItem(Interview interview, boolean shifted) {}

    /** HM được phân công (hoặc HR thay mặt) chốt giờ — ứng viên được thông báo từ đây. */
    @Transactional
    public InterviewResponse confirmByHm(CurrentUser actor, Long id) {
        Interview interview = findById(id);
        assertAssignedHmOrHr(interview, actor);
        if (interview.getStatus() != InterviewStatus.SCHEDULED) {
            throw new BusinessException("Chỉ xác nhận được lịch đang chờ phòng ban xác nhận");
        }
        markHmConfirmed(interview);
        return saveAndNotifyCandidate(interview);
    }

    /**
     * HM từ chối giờ HR đặt. Kèm giờ đề xuất → chờ HR duyệt; không kèm → hủy luôn.
     */
    @Transactional
    public InterviewResponse rejectByHm(CurrentUser actor, Long id, InterviewHmRejectRequest req) {
        Interview interview = findById(id);
        assertAssignedHmOrHr(interview, actor);
        if (interview.getStatus() != InterviewStatus.SCHEDULED) {
            throw new BusinessException("Chỉ từ chối được lịch đang chờ phòng ban xác nhận");
        }
        if (req.proposedScheduledAt() != null) {
            if (!req.proposedScheduledAt().isAfter(LocalDateTime.now())) {
                throw new BusinessException("Giờ đề xuất phải nằm trong tương lai");
            }
            if (req.proposedScheduledAt().equals(interview.getScheduledAt())) {
                throw new BusinessException("Giờ đề xuất phải khác giờ hiện tại");
            }
        }
        interview.setProposalNote(req.note());
        if (req.proposedScheduledAt() == null) {
            interview.setStatus(InterviewStatus.CANCELLED);
        } else {
            interview.setProposedScheduledAt(req.proposedScheduledAt());
            interview.setProposedBy(actor.userId());
            interview.setStatus(InterviewStatus.HM_RESCHEDULE_PROPOSED);
        }
        return toResponse(interviewRepository.save(interview));
    }

    /** HR duyệt giờ HM đề xuất — chốt luôn, không gửi lại cho HM xác nhận lần nữa. */
    @Transactional
    public InterviewResponse approveHmProposal(CurrentUser actor, Long id) {
        AuthorizationPolicy.requireHr(actor);
        Interview interview = findById(id);
        if (interview.getStatus() != InterviewStatus.HM_RESCHEDULE_PROPOSED) {
            throw new BusinessException("Buổi phỏng vấn này không có đề xuất đổi lịch đang chờ");
        }
        if (interview.getProposedScheduledAt() == null
                || !interview.getProposedScheduledAt().isAfter(LocalDateTime.now())) {
            throw new BusinessException("Giờ đề xuất đã qua, vui lòng yêu cầu phòng ban đề xuất lại");
        }
        interview.setScheduledAt(interview.getProposedScheduledAt());
        interview.resetReminders();
        interview.setProposedScheduledAt(null);
        interview.setProposalNote(null);
        interview.setProposedBy(null);
        markHmConfirmed(interview);
        return saveAndNotifyCandidate(interview);
    }

    /**
     * R21 "Từ chối đề xuất": giữ giờ cũ, xoá đề xuất, đưa về chờ phòng ban xác nhận lại giờ cũ.
     */
    @Transactional
    public InterviewResponse rejectHmProposal(CurrentUser actor, Long id) {
        AuthorizationPolicy.requireHr(actor);
        Interview interview = findById(id);
        if (interview.getStatus() != InterviewStatus.HM_RESCHEDULE_PROPOSED) {
            throw new BusinessException("Buổi phỏng vấn này không có đề xuất đổi lịch đang chờ");
        }
        interview.setProposedScheduledAt(null);
        interview.setProposalNote(null);
        interview.setProposedBy(null);
        interview.setStatus(InterviewStatus.SCHEDULED);
        return toResponse(interviewRepository.save(interview));
    }

    /**
     * R21 "Thêm người phỏng vấn": đặt lại danh sách người phỏng vấn. Người mới có phiếu đánh giá trống;
     * người bị bỏ chỉ được bỏ khi chưa nộp đánh giá. Buổi đã kết thúc / huỷ thì không sửa.
     */
    @Transactional
    public InterviewResponse updateInterviewers(CurrentUser actor, Long id, java.util.List<Long> interviewerIds) {
        AuthorizationPolicy.requireHr(actor);
        Interview interview = findById(id);
        if (interview.getStatus() == InterviewStatus.CANCELLED || interview.getStatus() == InterviewStatus.COMPLETED
                || interview.getStatus() == InterviewStatus.NO_SHOW) {
            throw new BusinessException("Không sửa người phỏng vấn của buổi đã kết thúc hoặc đã huỷ");
        }
        java.util.List<Long> wanted = interviewerIds == null ? java.util.List.of()
                : interviewerIds.stream().filter(java.util.Objects::nonNull).distinct().toList();
        if (wanted.isEmpty()) throw new BusinessException("Cần ít nhất một người phỏng vấn");

        Map<Long, InterviewEvaluation> evals = evaluationRepository.findByInterviewId(id).stream()
                .collect(Collectors.toMap(InterviewEvaluation::getInterviewerId, e -> e, (a, b) -> a));
        for (InterviewInterviewer current : java.util.List.copyOf(interview.getInterviewers())) {
            if (wanted.contains(current.getInterviewerId())) continue;
            InterviewEvaluation ev = evals.get(current.getInterviewerId());
            if (ev != null && ev.getSubmittedAt() != null) {
                throw new BusinessException(current.getInterviewerNameSnapshot() + " đã nộp đánh giá, không bỏ khỏi buổi được");
            }
            if (ev != null) evaluationRepository.delete(ev);
            interview.getInterviewers().remove(current);
        }
        java.util.Set<Long> existing = interview.getInterviewers().stream()
                .map(InterviewInterviewer::getInterviewerId).collect(Collectors.toSet());
        java.util.List<Long> added = wanted.stream().filter(x -> !existing.contains(x)).toList();
        if (!added.isEmpty()) {
            List<UserSummaryResponse> pool = allowedInterviewers();
            requireInterviewers(added, interview.getDepartmentId(), pool);
            Map<Long, String> names = pool.stream()
                    .collect(Collectors.toMap(UserSummaryResponse::id, UserSummaryResponse::fullName, (a, b) -> a));
            added.forEach(uid -> interview.getInterviewers().add(InterviewInterviewer.builder()
                    .interview(interview).interviewerId(uid).interviewerNameSnapshot(names.get(uid)).build()));
        }
        Interview saved = interviewRepository.save(interview);
        added.forEach(uid -> evaluationRepository.save(InterviewEvaluation.builder()
                .interview(saved).applicationId(saved.getApplicationId()).interviewerId(uid).build()));
        return toResponse(saved);
    }

    /** HM ghi nhận ứng viên đã xác nhận nhưng không đến. */
    @Transactional
    public InterviewResponse markNoShow(CurrentUser actor, Long id) {
        Interview interview = findById(id);
        assertAssignedHmOrHr(interview, actor);
        if (!InterviewStatus.HELD.contains(interview.getStatus())) {
            throw new BusinessException("Chỉ ghi nhận vắng mặt cho buổi ứng viên đã xác nhận");
        }
        if (interview.getScheduledAt().isAfter(LocalDateTime.now())) {
            throw new BusinessException("Chưa tới giờ phỏng vấn, chưa ghi nhận vắng mặt được");
        }
        interview.setStatus(InterviewStatus.NO_SHOW);
        return toResponse(interviewRepository.save(interview));
    }

    /**
     * HR dời lịch tại chỗ — không lưu lịch sử các lần dời. Nếu ứng viên đã xác nhận thì
     * giờ cũ hết giá trị: trạng thái lùi về HM_CONFIRMED và ứng viên phải xác nhận lại.
     * Trùng lịch chỉ cảnh báo ở giao diện, không chặn ở đây.
     */
    @Transactional
    public InterviewResponse update(CurrentUser actor, Long id, InterviewUpdateRequest req) {
        AuthorizationPolicy.requireHr(actor);
        Interview interview = findById(id);
        if (!InterviewStatus.RESCHEDULABLE.contains(interview.getStatus())) {
            throw new BusinessException("Không dời được lịch ở trạng thái hiện tại");
        }
        if (!req.scheduledAt().isAfter(LocalDateTime.now())) {
            throw new BusinessException("Thời gian mới phải nằm trong tương lai");
        }
        if (req.scheduledAt().withSecond(0).withNano(0)
                .equals(interview.getScheduledAt().withSecond(0).withNano(0))) {
            throw new BusinessException("Thời gian mới phải khác thời gian hiện tại");
        }
        if (req.format() == InterviewFormat.ONLINE
                && (req.meetingLink() == null || req.meetingLink().isBlank())) {
            throw new BusinessException("Phỏng vấn trực tuyến cần nhập đường dẫn họp");
        }
        if (req.format() == InterviewFormat.OFFLINE && req.workLocationId() == null) {
            throw new BusinessException("Phỏng vấn trực tiếp cần chọn địa điểm");
        }
        if (req.workLocationId() != null) {
            validateWorkLocation(req.workLocationId());
        }

        if (interview.getStatus() == InterviewStatus.CANDIDATE_DECLINED) {
            // Ứng viên xin dời: đặt giờ mới ngay trên buổi cũ, giữ người phỏng vấn, xoá lý do xin dời.
            interview.setScheduledAt(req.scheduledAt());
            interview.resetReminders();
            interview.setDurationMinutes(req.durationMinutes());
            interview.setFormat(req.format());
            interview.setWorkLocationId(req.workLocationId());
            interview.setMeetingLink(req.meetingLink());
            interview.setNote(req.note());
            interview.setCandidateDeclineReason(null);
            interview.setCandidateDeclinedAt(null);
            interview.setCandidateConfirmedAt(null);
            boolean actorInterviews = interview.getInterviewers().stream()
                    .anyMatch(i -> i.getInterviewerId().equals(actor.userId()));
            if (actorInterviews) {
                markHmConfirmed(interview);
                return saveAndNotifyCandidate(interview);
            }
            interview.setStatus(InterviewStatus.SCHEDULED);
            interview.setHmConfirmedAt(null);
            Interview saved = interviewRepository.save(interview);
            eventPublisher.publishInterviewScheduled(saved.getId(), saved.getApplicationId(), saved.getScheduledAt());
            return toResponse(saved);
        }

        boolean needsReconfirm = interview.getStatus() == InterviewStatus.CANDIDATE_CONFIRMED;
        boolean candidateAlreadyNotified = interview.getStatus() == InterviewStatus.HM_CONFIRMED;

        interview.setScheduledAt(req.scheduledAt());

        interview.resetReminders();
        interview.setDurationMinutes(req.durationMinutes());
        interview.setFormat(req.format());
        interview.setWorkLocationId(req.workLocationId());
        interview.setMeetingLink(req.meetingLink());
        interview.setNote(req.note());

        if (needsReconfirm) {
            interview.setCandidateConfirmedAt(null);
            markHmConfirmed(interview);
            return saveAndNotifyCandidate(interview);
        }
        if (candidateAlreadyNotified) {
            return saveAndNotifyCandidate(interview);
        }
        // Còn chờ phòng ban xác nhận: báo người phỏng vấn giờ mới để họ xác nhận lại đúng giờ.
        Interview saved = interviewRepository.save(interview);
        eventPublisher.publishInterviewScheduled(saved.getId(), saved.getApplicationId(), saved.getScheduledAt());
        return toResponse(saved);
    }

    private void markHmConfirmed(Interview interview) {
        interview.setStatus(InterviewStatus.HM_CONFIRMED);
        interview.setHmConfirmedAt(LocalDateTime.now());
    }

    /** Lưu rồi mới bắn sự kiện, tránh báo cho ứng viên một thay đổi chưa kịp ghi. */
    private InterviewResponse saveAndNotifyCandidate(Interview interview) {
        Interview saved = interviewRepository.save(interview);
        eventPublisher.publishInterviewHmConfirmed(
                saved.getId(), saved.getApplicationId(),
                saved.getScheduledAt(), saved.getCandidateNameSnapshot());
        return toResponse(saved);
    }

    /** HM phải được phân công đúng buổi này; HR và Admin thì toàn quyền. */
    private void assertAssignedHmOrHr(Interview interview, CurrentUser actor) {
        AuthorizationPolicy.Role role = AuthorizationPolicy.roleOf(actor);
        if (role == AuthorizationPolicy.Role.RECRUITER
                || role == AuthorizationPolicy.Role.COMPANY_ADMIN) {
            return;
        }
        boolean assigned = role == AuthorizationPolicy.Role.HIRING_MANAGER
                && interview.getInterviewers().stream()
                        .anyMatch(i -> i.getInterviewerId().equals(actor.userId()));
        if (!assigned) {
            throw new AccessDeniedException("Bạn không được phân công buổi phỏng vấn này");
        }
    }

    /**
     * Huỷ mọi buổi phỏng vấn chưa diễn ra và khung giờ đang chờ ứng viên chọn của một hồ sơ đã kết
     * thúc. Gọi từ sự kiện, không có người dùng — không gọi sang service khác. Trả về số mục đã huỷ.
     */
    @Transactional
    public int cancelOpenForClosedApplication(Long applicationId) {
        int cancelled = 0;
        for (Interview interview : interviewRepository.findByApplicationIdOrderByScheduledAtDesc(applicationId)) {
            if (InterviewStatus.CANCELLABLE.contains(interview.getStatus())
                    || interview.getStatus() == InterviewStatus.CANDIDATE_DECLINED) {
                interview.setStatus(InterviewStatus.CANCELLED);
                interviewRepository.save(interview);
                cancelled++;
            }
        }
        for (InterviewSlot slot : slotRepository.findByApplicationIdOrderByStartTimeAsc(applicationId)) {
            if (slot.getStatus() == InterviewSlotStatus.PROPOSED) {
                slot.setStatus(InterviewSlotStatus.CANCELLED);
                slotRepository.save(slot);
                cancelled++;
            }
        }
        return cancelled;
    }

    private static final java.time.format.DateTimeFormatter AUDIT_TIME =
            java.time.format.DateTimeFormatter.ofPattern("HH:mm dd/MM/yyyy");

    /** 3.11: controller gọi sau khi thao tác thành công để ghi nhật ký hệ thống. */
    public void recordAudit(Long actorUserId, String action, InterviewResponse interview, String prefix) {
        if (interview == null) return;
        String who = interview.candidateName() == null ? "" : " — " + interview.candidateName();
        String when = interview.scheduledAt() == null ? "" : " (" + interview.scheduledAt().format(AUDIT_TIME) + ")";
        eventPublisher.publishAudit(actorUserId, action, "INTERVIEW", interview.id(), prefix + who + when);
    }

    public void recordEvaluationAudit(Long actorUserId, String action, Long resourceId, String resourceType, String detail) {
        eventPublisher.publishAudit(actorUserId, action, resourceType, resourceId, detail);
    }

    @Transactional
    public InterviewResponse cancel(CurrentUser actor, Long id) {
        Interview interview = findById(id);
        fetchApplication(interview.getApplicationId());
        if (!InterviewStatus.CANCELLABLE.contains(interview.getStatus())) {
            throw new BusinessException("Không hủy được buổi phỏng vấn đã kết thúc");
        }
        // Ứng viên chỉ biết buổi này từ khi phòng ban chốt giờ — trước đó không báo huỷ cho ứng viên.
        boolean candidateNotified = interview.getStatus() == InterviewStatus.HM_CONFIRMED
                || interview.getStatus() == InterviewStatus.CANDIDATE_CONFIRMED;
        interview.setStatus(InterviewStatus.CANCELLED);
        Interview saved = interviewRepository.save(interview);
        eventPublisher.publishInterviewCancelled(new InterviewCancelledEvent(
                saved.getId(), saved.getApplicationId(), saved.getScheduledAt(), saved.getCandidateNameSnapshot(),
                saved.getInterviewers().stream().map(InterviewInterviewer::getInterviewerId).toList(),
                actor.userId(), candidateNotified));
        return toResponse(saved);
    }

    @Transactional
    public InterviewResponse confirmByCandidate(Long userId, Long id) {
        Interview interview = findById(id);
        long candidateId = resolveCandidateId(userId);
        if (!Objects.equals(interview.getCandidateId(), candidateId)) {
            throw new AccessDeniedException("Đây không phải lịch phỏng vấn của bạn");
        }
        if (interview.getStatus() != InterviewStatus.HM_CONFIRMED) {
            throw new BusinessException("Chỉ xác nhận được lịch đã được phòng ban chốt giờ");
        }
        interview.setStatus(InterviewStatus.CANDIDATE_CONFIRMED);
        interview.setCandidateConfirmedAt(LocalDateTime.now());
        Interview saved = interviewRepository.save(interview);

        eventPublisher.publishInterviewConfirmed(
                saved.getId(), saved.getApplicationId(),
                saved.getScheduledAt(), saved.getCandidateNameSnapshot());

        return toResponse(saved);
    }

    /**
     * Ứng viên xin dời lịch (lịch 1 giờ cố định — ứng viên chỉ Đồng ý / Từ chối). Được gửi khi lịch đã
     * được phòng ban chốt (kể cả đã xác nhận trước đó) và chưa tới giờ. Buổi chuyển CANDIDATE_DECLINED,
     * không còn chặn lịch; HR và người phỏng vấn nhận thông báo để đặt giờ mới.
     */
    @Transactional
    public InterviewResponse declineByCandidate(Long userId, Long id, String reason) {
        Interview interview = findById(id);
        long candidateId = resolveCandidateId(userId);
        if (!Objects.equals(interview.getCandidateId(), candidateId)) {
            throw new AccessDeniedException("Đây không phải lịch phỏng vấn của bạn");
        }
        if (interview.getStatus() != InterviewStatus.HM_CONFIRMED
                && interview.getStatus() != InterviewStatus.CANDIDATE_CONFIRMED) {
            throw new BusinessException("Chỉ xin dời được lịch đã được phòng ban chốt giờ");
        }
        if (!interview.getScheduledAt().isAfter(LocalDateTime.now())) {
            throw new BusinessException("Buổi phỏng vấn đã bắt đầu, không xin dời được nữa");
        }
        interview.setStatus(InterviewStatus.CANDIDATE_DECLINED);
        interview.setCandidateDeclineReason(reason.trim());
        interview.setCandidateDeclinedAt(LocalDateTime.now());
        Interview saved = interviewRepository.save(interview);

        eventPublisher.publishInterviewCandidateDeclined(new InterviewCandidateDeclinedEvent(
                saved.getId(), saved.getApplicationId(), saved.getScheduledAt(),
                saved.getCandidateNameSnapshot(), saved.getCandidateDeclineReason(),
                saved.getInterviewers().stream().map(InterviewInterviewer::getInterviewerId).toList(),
                saved.getAssignedRecruiterId()));

        return toResponse(saved);
    }

    /**
     * Buổi hết hạn hoặc đã huỷ chỉ hiện với ứng viên nếu trước đó họ đã được báo lịch (phòng ban đã chốt giờ);
     * buổi huỷ khi giờ còn đang thương lượng nội bộ thì ứng viên không biết tới.
     */
    private boolean visibleToCandidate(Interview interview) {
        if (interview.getStatus() == InterviewStatus.EXPIRED || interview.getStatus() == InterviewStatus.CANCELLED) {
            return interview.getHmConfirmedAt() != null;
        }
        return interview.getStatus().visibleToCandidate();
    }

    public void requireCanView(Interview interview, CurrentUser actor) {
        assertCanView(interview, actor);
    }

    private void assertCanView(Interview interview, CurrentUser actor) {
        AuthorizationPolicy.Role role = AuthorizationPolicy.roleOf(actor);
        if (role == AuthorizationPolicy.Role.SYSTEM) {
            return;
        }
        // COMPANY_ADMIN va HR (RECRUITER) deu phu trach toan cong ty, khong gioi han phong ban.
        if (role == AuthorizationPolicy.Role.COMPANY_ADMIN
                || role == AuthorizationPolicy.Role.RECRUITER) {
            return;
        }
        boolean sameDepartment = actor.departmentId() != null
                && actor.departmentId().equals(interview.getDepartmentId());
        if (role == AuthorizationPolicy.Role.HIRING_MANAGER) {
            boolean assigned = interview.getInterviewers().stream()
                    .anyMatch(i -> i.getInterviewerId().equals(actor.userId()));
            if (!sameDepartment && !assigned) {
                throw new AccessDeniedException("Bạn không được truy cập buổi phỏng vấn này");
            }
            return;
        }
        if (role == AuthorizationPolicy.Role.CANDIDATE) {
            long candidateId = resolveCandidateId(actor.userId());
            if (!Objects.equals(interview.getCandidateId(), candidateId)) {
                throw new AccessDeniedException("Đây không phải lịch phỏng vấn của bạn");
            }
            if (!visibleToCandidate(interview)) {
                throw new AccessDeniedException("Lịch phỏng vấn này chưa được công bố");
            }
            return;
        }
        throw new AccessDeniedException("Bạn không có quyền xem");
    }

    private void validateWorkLocation(Long workLocationId) {
        boolean valid = masterDataServiceClient.getWorkLocations().stream()
                .anyMatch(w -> w.id().equals(workLocationId) && w.active());
        if (!valid) throw new BusinessException("Địa điểm phỏng vấn không hợp lệ");
    }

    private String resolveWorkLocationName(Long workLocationId) {
        if (workLocationId == null) return null;
        return masterDataServiceClient.getWorkLocations().stream()
                .filter(w -> w.id().equals(workLocationId))
                .findFirst()
                .map(w -> w.name())
                .orElse(null);
    }

    private long resolveCandidateId(Long userId) {
        try {
            return candidateServiceClient.getByUserId(userId).id();
        } catch (Exception e) {
            throw new BusinessException("Không tìm thấy hồ sơ ứng viên gắn với tài khoản");
        }
    }

    private ApplicationSummaryResponse fetchApplication(Long applicationId) {
        try {
            return applicationServiceClient.getApplicationById(applicationId);
        } catch (Exception e) {
            throw new BusinessException("Không tìm thấy hồ sơ ứng tuyển");
        }
    }

    private CandidateInterviewResponse toCandidateResponse(Interview interview) {
        return new CandidateInterviewResponse(
                interview.getId(),
                interview.getApplicationId(),
                interview.getScheduledAt(),
                interview.getDurationMinutes(),
                interview.getFormat(),
                interview.getWorkLocationId(),
                interview.getMeetingLink(),
                interview.getStatus(),
                interview.getCandidateConfirmedAt() != null,
                interview.getInterviewers().stream()
                        .map(InterviewInterviewer::getInterviewerNameSnapshot)
                        .toList(),
                interview.getCandidateDeclineReason(),
                interview.getNote());
    }

    private Interview findById(Long id) {
        return interviewRepository.findById(id)
                .orElseThrow(() -> new BusinessException("Không tìm thấy buổi phỏng vấn"));
    }

    private InterviewResponse toResponse(Interview interview) {
        Map<Long, InterviewEvaluation> evalByInterviewer = evaluationRepository
                .findByInterviewId(interview.getId())
                .stream()
                .collect(Collectors.toMap(InterviewEvaluation::getInterviewerId, e -> e, (a, b) -> a));

        List<InterviewerSummary> interviewerSummaries = interview.getInterviewers().stream()
                .map(i -> new InterviewerSummary(
                        i.getInterviewerId(),
                        i.getInterviewerNameSnapshot(),
                        evalByInterviewer.containsKey(i.getInterviewerId())
                                && evalByInterviewer.get(i.getInterviewerId()).getSubmittedAt() != null))
                .toList();

        return new InterviewResponse(
                interview.getId(),
                interview.getApplicationId(),
                interview.getCandidateId(),
                interview.getCandidateNameSnapshot(),
                interview.getJobPostingId(),
                interview.getDepartmentId(),
                interview.getScheduledAt(),
                interview.getDurationMinutes(),
                interview.getFormat(),
                interview.getWorkLocationId(),
                interview.getMeetingLink(),
                interview.getNote(),
                interview.getStatus(),
                interview.getCandidateConfirmedAt() != null,
                interview.getHmConfirmedAt() != null,
                interview.getSessionId(),
                interview.getProposedScheduledAt(),
                interview.getProposalNote(),
                interviewerSummaries,
                interview.getCreatedAt(),
                interview.getProposedBy(),
                interview.getCandidateConfirmedAt(),
                interview.getCandidateDeclineReason(),
                interview.getCandidateDeclinedAt()
        );
    }

    public static final String INTERVIEWER_RULE =
            "Người phỏng vấn phải là Chuyên viên tuyển dụng hoặc Đại diện của phòng ban có hồ sơ, đang hoạt động";

    /** Chuyên viên tuyển dụng phỏng vấn được mọi hồ sơ; Đại diện phòng ban chỉ phỏng vấn hồ sơ của phòng mình. */
    public static boolean canInterview(UserSummaryResponse u, Long departmentId) {
        return "RECRUITER".equals(u.role())
                || ("HIRING_MANAGER".equals(u.role()) && departmentId != null && departmentId.equals(u.departmentId()));
    }

    private void requireInterviewers(List<Long> ids, Long departmentId, List<UserSummaryResponse> pool) {
        Map<Long, UserSummaryResponse> byId = (pool == null ? List.<UserSummaryResponse>of() : pool).stream()
                .collect(Collectors.toMap(UserSummaryResponse::id, u -> u, (a, b) -> a));
        for (Long id : ids) {
            UserSummaryResponse u = byId.get(id);
            if (u == null || !canInterview(u, departmentId)) throw new BusinessException(INTERVIEWER_RULE);
        }
    }

    private List<UserSummaryResponse> allowedInterviewers() {
        List<UserSummaryResponse> all = authServiceClient.getUsers(null);
        if (all == null) return List.of();
        return all.stream()
                .filter(u -> "HIRING_MANAGER".equals(u.role()) || "RECRUITER".equals(u.role()))
                .filter(u -> "ACTIVE".equals(u.status()))
                .toList();
    }
}
