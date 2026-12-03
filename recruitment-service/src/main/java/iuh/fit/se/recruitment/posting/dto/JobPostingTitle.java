package iuh.fit.se.recruitment.posting.dto;

/** Phần tối thiểu của một tin đã công khai: tên vị trí và phòng ban. */
public record JobPostingTitle(Long id, Long departmentId, String departmentName, String title) {}
