/**
 * Cờ ẩn chức năng trên giao diện (quyết định 26/11/2026, xem docs/KIEM_THU_UI_26-11-2026.md mục H).
 * Backend và dữ liệu vẫn giữ nguyên; đổi cờ thành true để hiện lại.
 */

/**
 * Kỹ năng (danh mục): không cho chọn ở hồ sơ ứng viên, yêu cầu tuyển dụng, tin tuyển dụng; không hiện ở Danh mục.
 * AI vẫn chấm CV dựa trên phần mô tả "Yêu cầu" của tin.
 */
export const SHOW_SKILLS = false;

/**
 * Nút tải tệp lịch (.ics) — "Thêm vào lịch" / "Tải tệp lịch" ở lịch phỏng vấn (nhân viên, ứng viên) và thư mời
 * nhận việc của ứng viên (quyết định 27/11/2026). Endpoint .ics ở interview-service vẫn giữ.
 */
export const SHOW_CALENDAR_FILE = false;
