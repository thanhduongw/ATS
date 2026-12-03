package iuh.fit.se.recruitment.posting;

import iuh.fit.se.recruitment.client.AuthServiceClient;
import iuh.fit.se.recruitment.client.MasterDataServiceClient;
import iuh.fit.se.recruitment.client.dto.CatalogItemResponse;
import iuh.fit.se.recruitment.client.dto.PipelineResponse;
import iuh.fit.se.recruitment.client.dto.UserSummaryResponse;
import iuh.fit.se.recruitment.common.PageResponse;
import iuh.fit.se.recruitment.event.AuditEventPublisher;
import iuh.fit.se.recruitment.exception.BusinessException;
import iuh.fit.se.recruitment.posting.dto.*;
import iuh.fit.se.recruitment.requisition.JobRequisition;
import iuh.fit.se.recruitment.requisition.JobRequisitionRepository;
import iuh.fit.se.recruitment.requisition.RequisitionStatus;
import iuh.fit.se.recruitment.security.AuthorizationPolicy;
import iuh.fit.se.recruitment.security.CurrentUser;
import lombok.RequiredArgsConstructor;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Sort;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.Set;

@Service
@RequiredArgsConstructor
public class JobPostingService {

    /** Trạng thái trước khi đăng — không được set thẳng qua endpoint /status hậu-publish. */
    private static final Set<PostingStatus> PRE_PUBLISH_STATUSES =
            Set.of(PostingStatus.DRAFT, PostingStatus.EDITING, PostingStatus.APPROVED);

    /** Các chuyển đổi hậu-publish hợp lệ cho endpoint /status. */
    private static final Map<PostingStatus, Set<PostingStatus>> POST_PUBLISH_TRANSITIONS = Map.of(
            PostingStatus.OPEN, Set.of(PostingStatus.PAUSED, PostingStatus.CLOSED),
            PostingStatus.PAUSED, Set.of(PostingStatus.OPEN, PostingStatus.CLOSED),
            PostingStatus.CLOSED, Set.of()
    );

    private final JobPostingRepository repository;
    private final JobRequisitionRepository requisitionRepository;
    private final MasterDataServiceClient masterDataServiceClient;
    private final AuthServiceClient authServiceClient;
    private final AuditEventPublisher auditEventPublisher;

    public PageResponse<JobPostingResponse> getAll(
            CurrentUser actor, PostingStatus status, Long employmentTypeId, Long workLocationId,
            String keyword, Integer page, Integer size) {

        AuthorizationPolicy.requireInternal(actor);
        AuthorizationPolicy.Role role = AuthorizationPolicy.roleOf(actor);
        // COMPANY_ADMIN va HR (RECRUITER) xem duoc tin tuyen dung cua moi phong ban.
        boolean restrictToDepartment = role == AuthorizationPolicy.Role.HIRING_MANAGER;
        Long scopeDepartmentId = restrictToDepartment ? actor.departmentId() : null;
        var spec = JobPostingSpecifications.build(
                scopeDepartmentId, null,
                status, employmentTypeId, workLocationId, keyword,
                restrictToDepartment);
        Map<Long, String> deptMap = buildCatalogMap(masterDataServiceClient.getDepartments());
        Map<Long, String> userNameMap = buildUserNameMap();

        if (page == null && size == null) {
            List<JobPosting> all = repository.findAll(spec, Sort.by(Sort.Direction.DESC, "createdAt"));
            return PageResponse.unpaged(all.stream().map(p -> toResponse(p, Map.of(), Map.of(), deptMap, userNameMap)).toList());
        }

        var pageable = PageRequest.of(
                page != null ? page : 0,
                size != null ? size : 20,
                Sort.by(Sort.Direction.DESC, "createdAt"));
        return PageResponse.of(repository.findAll(spec, pageable).map(p -> toResponse(p, Map.of(), Map.of(), deptMap, userNameMap)));
    }

    public JobPostingResponse getById(Long id, CurrentUser actor) {
        JobPosting posting = findById(id);
        JobRequisition requisition = posting.getRequisition();
        AuthorizationPolicy.requireCanViewJob(
                actor, requisition.getDepartmentId(), requisition.getApproverId());
        return toResponse(posting);
    }

    @Transactional
    public JobPostingResponse create(CurrentUser actor, JobPostingCreateRequest req) {
        JobRequisition requisition = requisitionRepository
                .findByIdAndDeletedAtIsNull(req.requisitionId())
                .orElseThrow(() -> new BusinessException("Không tìm thấy yêu cầu tuyển dụng"));
        AuthorizationPolicy.requireCanManageJob(actor, requisition.getDepartmentId(),
                requisition.getRequesterId(), requisition.getApproverId());

        if (requisition.getStatus() != RequisitionStatus.APPROVED) {
            throw new BusinessException("Chỉ tạo tin tuyển dụng từ yêu cầu đã được phê duyệt");
        }

        // Một requisition chỉ một tin đang hiệu lực (không bị soft-delete)
        if (repository.existsByRequisition_IdAndDeletedAtIsNull(requisition.getId())) {
            throw new BusinessException("Yêu cầu tuyển dụng này đã có tin đăng. Hãy sửa tin hiện có hoặc đóng tin cũ trước.");
        }

        validateEmploymentType(req.employmentTypeId());
        validateWorkLocation(req.workLocationId());
        validatePipeline(req.pipelineId());

        // Prefill lương: ưu tiên body FE; nếu null → lấy approved* từ requisition; nếu vẫn null → expected*
        BigDecimal salaryMin = req.salaryMin() != null
                ? req.salaryMin()
                : (requisition.getApprovedSalaryMin() != null
                ? requisition.getApprovedSalaryMin()
                : requisition.getExpectedSalaryMin());
        BigDecimal salaryMax = req.salaryMax() != null
                ? req.salaryMax()
                : (requisition.getApprovedSalaryMax() != null
                ? requisition.getApprovedSalaryMax()
                : requisition.getExpectedSalaryMax());

        // Prefill mô tả / tiêu đề nếu FE để trống
        String description = (req.description() != null && !req.description().isBlank())
                ? req.description()
                : requisition.getDescription();
        String title = (req.title() != null && !req.title().isBlank())
                ? req.title()
                : requisition.getTitle();
        List<Long> skillIds = (req.skillIds() != null && !req.skillIds().isEmpty())
                ? new java.util.ArrayList<>(req.skillIds())
                : new java.util.ArrayList<>(requisition.getSkillIds());
        String benchmarkCriteria = (req.benchmarkCriteria() != null && !req.benchmarkCriteria().isBlank())
                ? req.benchmarkCriteria()
                : null;

        JobPosting saved = repository.save(JobPosting.builder()
                .requisition(requisition)
                .title(title)
                .employmentTypeId(req.employmentTypeId())
                .workLocationId(req.workLocationId())
                .workArrangement(req.workArrangement())
                .experienceRequired(req.experienceRequired())
                .pipelineId(req.pipelineId())
                .salaryMin(salaryMin)
                .salaryMax(salaryMax)
                .description(description)
                .requirements(req.requirements())
                .benefits(req.benefits())
                .skillIds(skillIds)
                .benchmarkCriteria(benchmarkCriteria)
                .applicationDeadline(req.applicationDeadline())
                .urgent(Boolean.TRUE.equals(req.urgent()))
                .showSalary(req.showSalary() == null || req.showSalary())
                .status(PostingStatus.DRAFT)
                .pipelineLocked(false)
                .build());

        auditEventPublisher.publish(
                actor.userId(), "POSTING_CREATED", "JOB_POSTING", saved.getId(), null);

        return toResponse(saved);
    }

    @Transactional
    public JobPostingResponse update(Long id, CurrentUser actor, JobPostingUpdateRequest req) {
        JobPosting posting = findById(id);
        requireCanManage(actor, posting);

        if (posting.getStatus() == PostingStatus.CLOSED) {
            throw new BusinessException("Không thể sửa tin đã đóng");
        }
        if (posting.getStatus() == PostingStatus.APPROVED) {
            throw new BusinessException("Tin đang chờ đăng — chọn \"Sửa lại\" ở trang việc làm trước khi chỉnh nội dung");
        }
        if (posting.getStatus() == PostingStatus.OPEN || posting.getStatus() == PostingStatus.PAUSED) {
            return updateLive(posting, actor, req);
        }

        validateEmploymentType(req.employmentTypeId());
        validateWorkLocation(req.workLocationId());

        posting.setTitle(req.title());
        posting.setEmploymentTypeId(req.employmentTypeId());
        posting.setWorkLocationId(req.workLocationId());
        posting.setWorkArrangement(req.workArrangement());
        posting.setExperienceRequired(req.experienceRequired());
        posting.setSalaryMin(req.salaryMin());
        posting.setSalaryMax(req.salaryMax());
        posting.setDescription(req.description());
        posting.setRequirements(req.requirements());
        posting.setBenefits(req.benefits());
        posting.setSkillIds(req.skillIds() != null ? new java.util.ArrayList<>(req.skillIds()) : new java.util.ArrayList<>());
        String benchmarkCriteria = (req.benchmarkCriteria() != null && !req.benchmarkCriteria().isBlank())
                ? req.benchmarkCriteria()
                : null;
        posting.setBenchmarkCriteria(benchmarkCriteria);
        posting.setApplicationDeadline(req.applicationDeadline());
        posting.setUrgent(Boolean.TRUE.equals(req.urgent()));
        posting.setShowSalary(req.showSalary() == null || req.showSalary());

        return toResponse(repository.save(posting));
    }

    /**
     * Sửa trực tiếp tin ĐANG TUYỂN / TẠM DỪNG mà không đổi trạng thái (quyết định 16/11/2026): chỉ các phần không
     * làm đổi bản chất vị trí — mô tả, yêu cầu, quyền lợi, hạn nộp, lương hiển thị (trong khung đã duyệt), nhãn
     * "Tuyển gấp". Tiêu đề, loại hình, địa điểm, kỹ năng… giữ nguyên dù client có gửi giá trị khác.
     * Mỗi lần sửa ghi một dòng nhật ký nêu rõ phần nào đổi.
     */
    private JobPostingResponse updateLive(JobPosting posting, CurrentUser actor, JobPostingUpdateRequest req) {
        JobRequisition requisition = posting.getRequisition();
        BigDecimal floor = requisition.getApprovedSalaryMin() != null
                ? requisition.getApprovedSalaryMin() : requisition.getExpectedSalaryMin();
        BigDecimal ceiling = requisition.getApprovedSalaryMax() != null
                ? requisition.getApprovedSalaryMax() : requisition.getExpectedSalaryMax();
        if (req.salaryMin() != null && req.salaryMax() != null && req.salaryMin().compareTo(req.salaryMax()) > 0) {
            throw new BusinessException("Lương tối thiểu không được lớn hơn lương tối đa");
        }
        if ((req.salaryMin() != null && floor != null && req.salaryMin().compareTo(floor) < 0)
                || (req.salaryMax() != null && ceiling != null && req.salaryMax().compareTo(ceiling) > 0)) {
            throw new BusinessException("Mức lương phải nằm trong khung đã duyệt của yêu cầu tuyển dụng");
        }
        if (req.applicationDeadline() != null && req.applicationDeadline().isBefore(java.time.LocalDate.now())
                && !req.applicationDeadline().equals(posting.getApplicationDeadline())) {
            throw new BusinessException("Hạn nộp hồ sơ không được ở trong quá khứ");
        }

        java.util.List<String> changed = new java.util.ArrayList<>();
        if (!java.util.Objects.equals(posting.getDescription(), req.description())) changed.add("mô tả");
        if (!java.util.Objects.equals(posting.getRequirements(), req.requirements())) changed.add("yêu cầu");
        if (!java.util.Objects.equals(posting.getBenefits(), req.benefits())) changed.add("quyền lợi");
        if (!java.util.Objects.equals(posting.getApplicationDeadline(), req.applicationDeadline())) changed.add("hạn nộp");
        boolean salaryChanged = !sameAmount(posting.getSalaryMin(), req.salaryMin())
                || !sameAmount(posting.getSalaryMax(), req.salaryMax())
                || posting.isShowSalary() != (req.showSalary() == null || req.showSalary());
        if (salaryChanged) changed.add("lương hiển thị");
        if (posting.isUrgent() != Boolean.TRUE.equals(req.urgent())) changed.add("nhãn tuyển gấp");

        posting.setDescription(req.description());
        posting.setRequirements(req.requirements());
        posting.setBenefits(req.benefits());
        posting.setApplicationDeadline(req.applicationDeadline());
        posting.setSalaryMin(req.salaryMin());
        posting.setSalaryMax(req.salaryMax());
        posting.setShowSalary(req.showSalary() == null || req.showSalary());
        posting.setUrgent(Boolean.TRUE.equals(req.urgent()));
        JobPosting saved = repository.save(posting);

        if (!changed.isEmpty()) {
            auditEventPublisher.publish(actor.userId(), "POSTING_UPDATED", "JOB_POSTING", saved.getId(),
                    "Sửa khi đang tuyển: " + String.join(", ", changed));
        }
        return toResponse(saved);
    }

    private static boolean sameAmount(BigDecimal a, BigDecimal b) {
        return a == null ? b == null : b != null && a.compareTo(b) == 0;
    }

    @Transactional
    public JobPostingResponse changeStatus(Long id, CurrentUser actor, JobPostingStatusRequest req) {
        JobPosting posting = findById(id);
        requireCanManage(actor, posting);

        if (PRE_PUBLISH_STATUSES.contains(req.status())) {
            throw new BusinessException(
                    "Không thể chuyển thẳng về trạng thái này — dùng luồng Gửi duyệt / Sửa lại / Đăng tin");
        }
        if (PRE_PUBLISH_STATUSES.contains(posting.getStatus())) {
            throw new BusinessException("Tin chưa được đăng — hãy Gửi duyệt và Đăng tin trước");
        }
        if (!POST_PUBLISH_TRANSITIONS.getOrDefault(posting.getStatus(), Set.of()).contains(req.status())) {
            throw new BusinessException("Không thể chuyển từ trạng thái hiện tại sang trạng thái này");
        }

        PostingStatus from = posting.getStatus();
        posting.setStatus(req.status());
        if (req.status() == PostingStatus.CLOSED) {
            posting.setClosedAt(LocalDateTime.now());
        }
        JobPosting saved = repository.save(posting);
        auditEventPublisher.publish(actor.userId(), "POSTING_STATUS_CHANGED", "JOB_POSTING", saved.getId(),
                statusLabel(from) + " → " + statusLabel(req.status()));
        return toResponse(saved);
    }

    /** DRAFT/EDITING → APPROVED. HR tự xác nhận nội dung đã sẵn sàng (không có role duyệt thứ 2). */
    @Transactional
    public JobPostingResponse submitReview(CurrentUser actor, Long id) {
        JobPosting posting = findById(id);
        requireCanManage(actor, posting);
        if (posting.getStatus() != PostingStatus.DRAFT && posting.getStatus() != PostingStatus.EDITING) {
            throw new BusinessException("Chỉ gửi duyệt được tin đang ở trạng thái Bản nháp hoặc Đang chỉnh sửa");
        }
        validateReadyForApproval(posting);

        LocalDateTime now = LocalDateTime.now();
        posting.setSubmittedAt(now);
        posting.setApprovedAt(now);
        posting.setApprovedBy(actor.userId());
        posting.setStatus(PostingStatus.APPROVED);
        return toResponse(repository.save(posting));
    }

    /** APPROVED → EDITING. HR tự thu hồi tin đã duyệt để sửa tiếp trước khi đăng. */
    @Transactional
    public JobPostingResponse requestEdit(Long id, CurrentUser actor) {
        JobPosting posting = findById(id);
        requireCanManage(actor, posting);
        if (posting.getStatus() != PostingStatus.APPROVED) {
            throw new BusinessException("Chỉ sửa lại được tin đang ở trạng thái Đã duyệt");
        }
        posting.setStatus(PostingStatus.EDITING);
        return toResponse(repository.save(posting));
    }

    /** APPROVED → OPEN (đăng công khai). */
    @Transactional
    public JobPostingResponse publish(CurrentUser actor, Long id) {
        JobPosting posting = findById(id);
        requireCanManage(actor, posting);
        if (posting.getStatus() != PostingStatus.APPROVED) {
            throw new BusinessException("Chỉ đăng được tin đang ở trạng thái Đã duyệt");
        }
        posting.setStatus(PostingStatus.OPEN);
        posting.setPublishedAt(LocalDateTime.now());
        JobPosting saved = repository.save(posting);

        auditEventPublisher.publish(actor.userId(), "POSTING_PUBLISHED", "JOB_POSTING", saved.getId(), null);

        return toResponse(saved);
    }

    /**
     * Đóng tin khi số ứng viên đã nhận việc đạt chỉ tiêu (số lượng của yêu cầu tuyển dụng). Chỉ áp cho tin
     * Đang tuyển / Tạm dừng; hồ sơ còn lại vẫn giữ để HR xử lý tiếp. Gọi từ listener nên không có người thực hiện.
     */
    @Transactional
    public void closeIfFilled(Long postingId, long acceptedCount) {
        repository.findById(postingId).ifPresent(posting -> {
            if (posting.getStatus() != PostingStatus.OPEN && posting.getStatus() != PostingStatus.PAUSED) return;
            Integer quantity = posting.getRequisition() != null ? posting.getRequisition().getQuantity() : null;
            if (quantity == null || quantity <= 0 || acceptedCount < quantity) return;
            PostingStatus from = posting.getStatus();
            posting.setStatus(PostingStatus.CLOSED);
            posting.setClosedAt(LocalDateTime.now());
            repository.save(posting);
            auditEventPublisher.publish(null, "POSTING_STATUS_CHANGED", "JOB_POSTING", posting.getId(),
                    statusLabel(from) + " → " + statusLabel(PostingStatus.CLOSED) + " (đã tuyển đủ " + quantity + " người)");
        });
    }

    private void validateReadyForApproval(JobPosting posting) {
        if (posting.getTitle() == null || posting.getTitle().isBlank()
                || posting.getDescription() == null || posting.getDescription().isBlank()
                || posting.getRequirements() == null || posting.getRequirements().isBlank()
                || posting.getEmploymentTypeId() == null
                || posting.getWorkLocationId() == null
                || posting.getPipelineId() == null) {
            throw new BusinessException(
                    "Tin tuyển dụng chưa đủ thông tin bắt buộc (tiêu đề, mô tả, yêu cầu, loại hình, địa điểm, quy trình)");
        }
    }

    @Transactional
    public void softDelete(Long id, CurrentUser actor) {
        JobPosting posting = findById(id);
        requireCanManage(actor, posting);
        if (posting.isPipelineLocked()) {
            throw new BusinessException("Không thể xóa tin tuyển dụng đã có ứng viên nộp hồ sơ");
        }
        posting.setDeletedAt(LocalDateTime.now());
        repository.save(posting);
        auditEventPublisher.publish(actor.userId(), "JOB_POSTING_DELETED", "JOB_POSTING", id, null);
    }

    private void validateEmploymentType(Long id) {
        boolean valid = masterDataServiceClient.getEmploymentTypes().stream()
                .anyMatch(e -> e.id().equals(id) && e.active());
        if (!valid) throw new BusinessException("Loại hình làm việc không hợp lệ");
    }

    private void validateWorkLocation(Long id) {
        boolean valid = masterDataServiceClient.getWorkLocations().stream()
                .anyMatch(w -> w.id().equals(id) && w.active());
        if (!valid) throw new BusinessException("Địa điểm làm việc không hợp lệ");
    }

    private void validatePipeline(Long id) {
        PipelineResponse pipeline = masterDataServiceClient.getPipelineById(id);
        if (pipeline == null || !pipeline.active()) {
            throw new BusinessException("Quy trình tuyển dụng không hợp lệ hoặc đã bị ẩn");
        }
    }

    private JobPosting findById(Long id) {
        return repository.findByIdAndDeletedAtIsNull(id)
                .orElseThrow(() -> new BusinessException("Không tìm thấy tin tuyển dụng"));
    }

    private static String statusLabel(PostingStatus status) {
        return switch (status) {
            case DRAFT -> "Bản nháp";
            case EDITING -> "Đang chỉnh sửa";
            case APPROVED -> "Chờ đăng";
            case OPEN -> "Đang tuyển";
            case PAUSED -> "Tạm dừng";
            case CLOSED -> "Đã đóng";
        };
    }

    private void requireCanManage(CurrentUser actor, JobPosting posting) {
        JobRequisition requisition = posting.getRequisition();
        AuthorizationPolicy.requireCanManageJob(actor, requisition.getDepartmentId(),
                requisition.getRequesterId(), requisition.getApproverId());
    }

    private JobPostingResponse toResponse(JobPosting p) {
        Map<Long, String> deptMap = buildCatalogMap(masterDataServiceClient.getDepartments());
        return toResponse(p, Map.of(), Map.of(), deptMap, buildUserNameMap());
    }

    private JobPostingResponse toResponse(
            JobPosting p, Map<Long, String> empMap, Map<Long, String> locMap,
            Map<Long, String> deptMap, Map<Long, String> userNameMap) {
        Long departmentId = p.getRequisition().getDepartmentId();
        return new JobPostingResponse(
                p.getId(), p.getRequisition().getId(),
                p.getRequisition().getQuantity(), p.getTitle(),
                p.getEmploymentTypeId(), p.getWorkLocationId(), p.getWorkArrangement(), p.getExperienceRequired(),
                p.getPipelineId(),
                p.getSalaryMin(), p.getSalaryMax(),
                p.getDescription(), p.getRequirements(), p.getBenefits(), p.getSkillIds(),
                p.getBenchmarkCriteria(),
                p.getStatus(), p.isPipelineLocked(), p.getCreatedAt(),
                p.getSubmittedAt(), p.getApprovedAt(), p.getApprovedBy(),
                p.getApprovedBy() != null ? userNameMap.get(p.getApprovedBy()) : null,
                p.getPublishedAt(), p.getClosedAt(),
                empMap.get(p.getEmploymentTypeId()), locMap.get(p.getWorkLocationId()),
                departmentId, deptMap.get(departmentId),
                p.getApplicationDeadline(), p.isUrgent(), p.isShowSalary()
        );
    }

    private Map<Long, String> buildUserNameMap() {
        return authServiceClient.getUsers(null).stream()
                .collect(java.util.stream.Collectors.toMap(
                        UserSummaryResponse::id, UserSummaryResponse::fullName, (a, b) -> a));
    }

    /** Danh sách tin OPEN cho Candidate (career portal — kèm tên loại hình/địa điểm, lọc tùy chọn). */
    public List<JobPostingResponse> getOpen(Long employmentTypeId, Long workLocationId) {
        Map<Long, String> empMap = buildCatalogMap(masterDataServiceClient.getEmploymentTypes());
        Map<Long, String> locMap = buildCatalogMap(masterDataServiceClient.getWorkLocations());
        Map<Long, String> deptMap = buildCatalogMap(masterDataServiceClient.getDepartments());
        return repository
                .findByStatusAndDeletedAtIsNullOrderByCreatedAtDesc(PostingStatus.OPEN)
                .stream()
                .filter(p -> employmentTypeId == null || employmentTypeId.equals(p.getEmploymentTypeId()))
                .filter(p -> workLocationId == null || workLocationId.equals(p.getWorkLocationId()))
                .map(p -> toResponse(p, empMap, locMap, deptMap, Map.of()))
                .toList();
    }

    /** Candidate xem chi tiết — chỉ khi OPEN. */
    public JobPostingTitle getPublishedTitle(Long id) {
        JobPosting posting = findById(id);
        // Tin chưa từng đăng thì không được lộ tên.
        if (posting.getPublishedAt() == null) {
            throw new BusinessException("Không tìm thấy tin tuyển dụng");
        }
        JobPostingResponse full = toResponse(posting, Map.of(), Map.of(),
                buildCatalogMap(masterDataServiceClient.getDepartments()), Map.of());
        return new JobPostingTitle(full.id(), full.departmentId(), full.departmentName(), full.title());
    }

    public JobPostingResponse getOpenById(Long id) {
        JobPosting posting = findById(id);
        if (posting.getStatus() != PostingStatus.OPEN) {
            throw new BusinessException("Tin tuyển dụng không còn mở hoặc không tồn tại");
        }
        Map<Long, String> empMap = buildCatalogMap(masterDataServiceClient.getEmploymentTypes());
        Map<Long, String> locMap = buildCatalogMap(masterDataServiceClient.getWorkLocations());
        Map<Long, String> deptMap = buildCatalogMap(masterDataServiceClient.getDepartments());
        return toResponse(posting, empMap, locMap, deptMap, Map.of());
    }

    private Map<Long, String> buildCatalogMap(List<CatalogItemResponse> items) {
        if (items == null) return Map.of();
        return items.stream().collect(java.util.stream.Collectors.toMap(
                CatalogItemResponse::id, CatalogItemResponse::name, (a, b) -> a));
    }
}
