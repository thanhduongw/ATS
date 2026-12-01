package iuh.fit.se.interview.scheduling;

import iuh.fit.se.interview.client.ApplicationServiceClient;
import iuh.fit.se.interview.client.AuthServiceClient;
import iuh.fit.se.interview.client.CandidateServiceClient;
import iuh.fit.se.interview.client.dto.ApplicationSummaryResponse;
import iuh.fit.se.interview.client.dto.CandidateSummaryResponse;
import iuh.fit.se.interview.client.dto.UserSummaryResponse;
import iuh.fit.se.interview.common.AccessGuard;
import iuh.fit.se.interview.evaluation.InterviewEvaluation;
import iuh.fit.se.interview.evaluation.InterviewEvaluationRepository;
import iuh.fit.se.interview.event.InterviewEventPublisher;
import iuh.fit.se.interview.exception.BusinessException;
import iuh.fit.se.interview.interview.*;
import iuh.fit.se.interview.interview.dto.InterviewResponse;
import iuh.fit.se.interview.interview.dto.InterviewerSummary;
import iuh.fit.se.interview.scheduling.dto.InterviewSlotResponse;
import iuh.fit.se.interview.scheduling.dto.SlotBatchCreateRequest;
import iuh.fit.se.interview.scheduling.dto.SlotConfirmRequest;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Duration;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

@Service
@RequiredArgsConstructor
public class InterviewSlotService {

    private final InterviewSlotRepository slotRepository;
    private final InterviewRepository interviewRepository;
    private final InterviewEvaluationRepository evaluationRepository;
    private final ApplicationServiceClient applicationServiceClient;
    private final CandidateServiceClient candidateServiceClient;
    private final AuthServiceClient authServiceClient;
    private final InterviewEventPublisher eventPublisher;

    /**
     * Xếp lịch 3 bên: HR đề xuất nhiều khung giờ cho một hồ sơ (trạng thái PROPOSED); phòng ban và ứng viên
     * mỗi bên tự xác nhận khung phù hợp. Khung nào cả hai cùng xác nhận thì {@code matched = true},
     * và HR chốt bằng {@link #selectSlot} để sinh buổi phỏng vấn thật.
     */
    @Transactional
    public List<InterviewSlotResponse> createBatch(
            Long actorUserId, String role, SlotBatchCreateRequest req) {

        AccessGuard.requireHr(role);

        ApplicationSummaryResponse application = fetchApplication(req.applicationId());
        if ("REJECTED".equals(application.currentStageType()) || "HIRED".equals(application.currentStageType())) {
            throw new BusinessException("Không thể tạo khung giờ cho hồ sơ đã kết thúc");
        }
        if (req.interviewerIds() != null && !req.interviewerIds().isEmpty()) {
            java.util.Map<Long, UserSummaryResponse> users = java.util.Optional.ofNullable(authServiceClient.getUsers(null))
                    .orElse(List.of()).stream()
                    .filter(u -> "ACTIVE".equals(u.status()))
                    .collect(Collectors.toMap(UserSummaryResponse::id, u -> u, (x, y) -> x));
            for (Long id : req.interviewerIds()) {
                UserSummaryResponse u = users.get(id);
                if (u == null || !iuh.fit.se.interview.interview.InterviewService.canInterview(u, application.departmentId())) {
                    throw new BusinessException(iuh.fit.se.interview.interview.InterviewService.INTERVIEWER_RULE);
                }
            }
        }

        List<InterviewSlot> slotsToSave = req.slots().stream()
                .map(s -> InterviewSlot.builder()
                        .applicationId(req.applicationId())
                        .candidateNameSnapshot(application.candidateName())
                        .startTime(s.startTime())
                        .endTime(s.endTime())
                        .format(req.format())
                        .workLocationId(req.workLocationId())
                        .meetingLink(req.meetingLink())
                        .status(InterviewSlotStatus.PROPOSED)
                        .departmentConfirmed(false)
                        .candidateConfirmed(false)
                        .matched(false)
                        .interviewerIds(joinIds(req.interviewerIds()))
                        .note(req.note())
                        .responseDeadline(req.responseDeadline())
                        .build())
                .toList();

        List<InterviewSlot> saved = slotRepository.saveAll(slotsToSave);
        return saved.stream().map(this::toResponse).toList();
    }

    @Transactional(readOnly = true)
    public List<InterviewSlotResponse> getSlots(Long applicationId) {
        return slotRepository.findByApplicationIdOrderByStartTimeAsc(applicationId)
                .stream()
                .map(this::toResponse)
                .toList();
    }

    public void requireApplicationAccess(Long applicationId) {
        fetchApplication(applicationId);
    }

    // Mỗi vai trò chỉ thấy khung đang chờ chính mình trả lời: ứng viên thấy khung của hồ sơ mình chưa xác nhận,
    // phòng ban thấy khung chưa xác nhận thuộc hồ sơ mình được xem, quản trị viên thấy tất cả.
    @Transactional(readOnly = true)
    public List<InterviewSlotResponse> getMyPendingSlots(Long userId, String role) {
        List<InterviewSlot> proposed = slotRepository.findByStatusOrderByStartTimeAsc(
                InterviewSlotStatus.PROPOSED);

        if (AccessGuard.isCandidate(role)) {
            Long candidateId = resolveCandidateId(userId);
            return proposed.stream()
                    .filter(s -> {
                        try {
                            ApplicationSummaryResponse app = fetchApplication(s.getApplicationId());
                            return candidateId.equals(app.candidateId()) && !s.isCandidateConfirmed();
                        } catch (Exception e) {
                            return false;
                        }
                    })
                    .map(this::toResponse)
                    .toList();
        }

        if (AccessGuard.isDepartment(role)) {
            return proposed.stream()
                    .filter(s -> !s.isDepartmentConfirmed())
                    .filter(s -> canAccessApplication(s.getApplicationId()))
                    .map(this::toResponse)
                    .toList();
        }

        if ("COMPANY_ADMIN".equals(role)) {
            return proposed.stream().map(this::toResponse).toList();
        }

        return proposed.stream()
                .filter(s -> canAccessApplication(s.getApplicationId()))
                .map(this::toResponse)
                .toList();
    }

    @Transactional
    public InterviewSlotResponse confirmSlot(
            Long userId, String role, Long slotId, SlotConfirmRequest req) {

        InterviewSlot slot = slotRepository.findById(slotId)
                .orElseThrow(() -> new BusinessException("Không tìm thấy khung giờ"));
        fetchApplication(slot.getApplicationId());

        if (slot.getStatus() != InterviewSlotStatus.PROPOSED) {
            throw new BusinessException("Chỉ xác nhận được khung giờ đang đề xuất");
        }

        if (AccessGuard.isCandidate(role)) {
            if (req.available() && slot.getResponseDeadline() != null && slot.getResponseDeadline().isBefore(LocalDateTime.now())) {
                throw new BusinessException("Đã hết hạn chọn giờ. Liên hệ người phụ trách để được gửi lịch mới.");
            }
            slot.setCandidateConfirmed(req.available());
        } else if (AccessGuard.isDepartment(role)) {
            slot.setDepartmentConfirmed(req.available());
        } else if (AccessGuard.isHr(role)) {
            slot.setDepartmentConfirmed(req.available());
            slot.setCandidateConfirmed(req.available());
        }

        // "Khớp" chỉ khi cả hai bên cùng xác nhận; một bên rút lại (available = false) thì khung hết khớp.
        slot.setMatched(slot.isDepartmentConfirmed() && slot.isCandidateConfirmed());
        InterviewSlot saved = slotRepository.save(slot);
        return toResponse(saved);
    }

    /**
     * HR chốt một khung giờ: khung đó thành SELECTED, các khung còn đề xuất của cùng hồ sơ bị huỷ, rồi tạo
     * buổi phỏng vấn SCHEDULED. Người phỏng vấn lấy theo HR đã chọn; nếu không chọn thì mặc định là
     * một đại diện phòng ban đang hoạt động cùng phòng với hồ sơ.
     */
    @Transactional
    public InterviewResponse selectSlot(Long actorUserId, String role, Long slotId) {
        AccessGuard.requireHr(role);

        InterviewSlot slot = slotRepository.findById(slotId)
                .orElseThrow(() -> new BusinessException("Không tìm thấy khung giờ"));
        ApplicationSummaryResponse application = fetchApplication(slot.getApplicationId());

        slot.setStatus(InterviewSlotStatus.SELECTED);
        slotRepository.save(slot);

        // Cancel other proposed slots of the same application
        List<InterviewSlot> others = slotRepository.findByApplicationIdAndIdNot(
                slot.getApplicationId(), slot.getId());
        others.forEach(o -> {
            if (o.getStatus() == InterviewSlotStatus.PROPOSED) {
                o.setStatus(InterviewSlotStatus.CANCELLED);
            }
        });
        slotRepository.saveAll(others);

        // Automatically create Interview
        long duration = Duration.between(slot.getStartTime(), slot.getEndTime()).toMinutes();
        int durationMinutes = duration > 0 ? (int) duration : 60;

        List<UserSummaryResponse> interviewerPool = authServiceClient.getUsers("HIRING_MANAGER");
        // Nguoi phong van mac dinh: Dai dien phong ban dang hoat dong CUNG phong voi ho so
        // (truoc day lay nguoi dau tien cua ca cong ty). Khong co ai cung phong thi de trong de HR gan sau.
        List<Long> chosen = splitIds(slot.getInterviewerIds());
        List<Long> interviewerIds = !chosen.isEmpty() ? chosen : interviewerPool == null ? List.of() : interviewerPool.stream()
                .filter(u -> application.departmentId() != null && application.departmentId().equals(u.departmentId()))
                .filter(u -> u.status() == null || "ACTIVE".equals(u.status()))
                .map(UserSummaryResponse::id)
                .limit(1)
                .toList();

        Interview interview = Interview.builder()
                .applicationId(slot.getApplicationId())
                .jobPostingId(application.jobPostingId())
                .departmentId(application.departmentId())
                .assignedRecruiterId(application.assignedRecruiterId())
                .candidateId(application.candidateId())
                .candidateNameSnapshot(application.candidateName())
                .scheduledAt(slot.getStartTime())
                .durationMinutes(durationMinutes)
                .format(slot.getFormat())
                .workLocationId(slot.getWorkLocationId())
                .meetingLink(slot.getMeetingLink())
                .status(InterviewStatus.SCHEDULED)
                .note(slot.getNote() != null && !slot.getNote().isBlank()
                        ? slot.getNote() : "Tạo tự động từ khung giờ xếp lịch 3 bên #" + slot.getId())
                .build();

        // Tên người phỏng vấn: người HR chọn có thể là HR hoặc đại diện phòng ban → tra trong toàn bộ người dùng.
        List<UserSummaryResponse> nameSource = chosen.isEmpty() ? interviewerPool : authServiceClient.getUsers(null);
        if (nameSource != null) {
            Map<Long, String> nameMap = nameSource.stream()
                    .collect(Collectors.toMap(UserSummaryResponse::id, UserSummaryResponse::fullName, (a, b) -> a));

            interviewerIds.forEach(id -> interview.getInterviewers().add(
                    InterviewInterviewer.builder()
                            .interview(interview)
                            .interviewerId(id)
                            .interviewerNameSnapshot(nameMap.get(id))
                            .build()
            ));
        }

        Interview savedInterview = interviewRepository.save(interview);

        interviewerIds.forEach(id -> evaluationRepository.save(
                InterviewEvaluation.builder()
                        .interview(savedInterview)
                        // Cột application_id NOT NULL — thiếu dòng này thì chốt khung giờ báo lỗi 500.
                        .applicationId(savedInterview.getApplicationId())
                        .interviewerId(id)
                        .build()
        ));

        eventPublisher.publishInterviewScheduled(
                savedInterview.getId(), savedInterview.getApplicationId(), savedInterview.getScheduledAt());

        return toInterviewResponse(savedInterview);
    }

    private ApplicationSummaryResponse fetchApplication(Long applicationId) {
        try {
            return applicationServiceClient.getApplicationById(applicationId);
        } catch (Exception e) {
            throw new BusinessException("Không tìm thấy hồ sơ ứng tuyển");
        }
    }

    private boolean canAccessApplication(Long applicationId) {
        try {
            fetchApplication(applicationId);
            return true;
        } catch (RuntimeException exception) {
            return false;
        }
    }

    private Long resolveCandidateId(Long userId) {
        try {
            CandidateSummaryResponse res = candidateServiceClient.getByUserId(userId);
            return res.id();
        } catch (Exception e) {
            throw new BusinessException("Không tìm thấy hồ sơ ứng viên");
        }
    }

    private static String joinIds(List<Long> ids) {
        if (ids == null || ids.isEmpty()) return null;
        return ids.stream().filter(java.util.Objects::nonNull).distinct().map(String::valueOf)
                .collect(Collectors.joining(","));
    }

    private static List<Long> splitIds(String raw) {
        if (raw == null || raw.isBlank()) return List.of();
        return java.util.Arrays.stream(raw.split(",")).map(String::trim).filter(x -> !x.isEmpty())
                .map(Long::valueOf).toList();
    }

    private InterviewSlotResponse toResponse(InterviewSlot slot) {
        return new InterviewSlotResponse(
                slot.getId(),
                slot.getApplicationId(),
                slot.getCandidateNameSnapshot(),
                slot.getStartTime(),
                slot.getEndTime(),
                slot.getFormat(),
                slot.getWorkLocationId(),
                slot.getMeetingLink(),
                slot.getStatus(),
                slot.isDepartmentConfirmed(),
                slot.isCandidateConfirmed(),
                slot.isMatched(),
                splitIds(slot.getInterviewerIds()),
                slot.getNote(),
                slot.getResponseDeadline()
        );
    }

    private InterviewResponse toInterviewResponse(Interview interview) {
        List<InterviewerSummary> interviewerSummaries = interview.getInterviewers() != null
                ? interview.getInterviewers().stream()
                .map(i -> new InterviewerSummary(i.getInterviewerId(), i.getInterviewerNameSnapshot(), false))
                .toList()
                : new ArrayList<>();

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
}
