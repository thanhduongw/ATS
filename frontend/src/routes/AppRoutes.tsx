import { Navigate, Route, Routes } from "react-router-dom";
import GuestRoute from "../components/GuestRoute";
import ProtectedRoute from "../components/ProtectedRoute";
import RoleRoute from "../components/RoleRoute";
import RoleShell from "../layouts/RoleShell";
import PublicLayout from "../layouts/PublicLayout";
import RegisterPage from "../features/auth/pages/RegisterPage";
import VerifyEmailPage from "../features/auth/pages/VerifyEmailPage";
import LoginPage from "../features/auth/pages/LoginPage";
import OAuth2CallbackPage from "../features/auth/pages/OAuth2CallbackPage";
import ForgotPasswordPage from "../features/auth/pages/ForgotPasswordPage";
import ResetPasswordPage from "../features/auth/pages/ResetPasswordPage";
import AccountSettingsPage from "../features/auth/pages/AccountSettingsPage";
import CompanyOverviewPage from "../features/overview/pages/CompanyOverviewPage";
import DepartmentOverviewPage from "../features/overview/pages/DepartmentOverviewPage";
import MasterDataPage from "../features/masterdata/pages/MasterDataPage";
import CatalogDetailPage from "../features/masterdata/pages/CatalogDetailPage";
import RecruitmentPage from "../features/recruitment/pages/RecruitmentPage";
import PostingHubPage from "../features/recruitment/pages/PostingHubPage";
import CandidateApplicationDetailPage from "../features/candidate/pages/CandidateApplicationDetailPage";
import ApplicationsPage from "../features/candidate/pages/ApplicationsPage";
import CandidateProfilePage from "../features/candidate/pages/CandidateProfilePage";
import ApplyJobPage from "../features/public/pages/ApplyJobPage";
import ScheduleInterviewPage from "../features/interview/pages/ScheduleInterviewPage";
import InterviewDetailPage from "../features/interview/pages/InterviewDetailPage";
import PostingFormPage from "../features/recruitment/pages/PostingFormPage";
import MyApplicationsPage from "../features/candidate/pages/MyApplicationsPage";
import InterviewSchedulePage from "../features/interview/pages/InterviewSchedulePage";
import EvaluationsPage from "../features/interview/pages/EvaluationsPage";
import InterviewsPage from "../features/interview/pages/InterviewsPage";
import EvaluationFormPage from "../features/interview/pages/EvaluationFormPage";
import CandidateInterviewsPage from "../features/interview/pages/CandidateInterviewsPage";
import OffersPage from "../features/offer/pages/OffersPage";
import CandidateOffersPage from "../features/offer/pages/CandidateOffersPage";
import CandidateComparisonPage from "../features/offer/pages/CandidateComparisonPage";
import OfferCreatePage from "../features/offer/pages/OfferCreatePage";
import OfferDetailPage from "../features/offer/pages/OfferDetailPage";
import OfferCandidateViewPage from "../features/offer/pages/OfferCandidateViewPage";
import AuditLogPage from "../features/auditlog/pages/AuditLogPage";
import NotificationsPage from "../features/notification/pages/NotificationsPage";
import CompanyJobsPage from "../features/public/pages/CompanyJobsPage";
import UsersPage from "../features/admin/pages/UsersPage";
import InviteUserPage from "../features/admin/pages/InviteUserPage";
import RolesPage from "../features/admin/pages/RolesPage";
import UserDetailPage from "../features/admin/pages/UserDetailPage";
import CompanyPage from "../features/admin/pages/CompanyPage";
import AcceptInvitePage from "../features/auth/pages/AcceptInvitePage";
import MyWorkPage from "../features/home/pages/MyWorkPage";
import RequisitionDetailPage from "../features/recruitment/pages/RequisitionDetailPage";
import RequisitionFormPage from "../features/recruitment/pages/RequisitionFormPage";
import ResultsPage from "../features/results/pages/ResultsPage";
import PositionResultPage from "../features/results/pages/PositionResultPage";
import JobDetailApplyPage from "../features/public/pages/JobDetailApplyPage";
import CandidateHomePage from "../features/candidate/pages/CandidateHomePage";
import CareersLandingPage from "../features/careers/pages/CareersLandingPage";
import CareersEditorPage from "../features/careers/pages/CareersEditorPage";
import MyApplicationDetailPage from "../features/candidate/pages/MyApplicationDetailPage";


/**
 * Vai trò vận hành tuyển dụng (ứng viên, phỏng vấn, thư mời…).
 * Quyết định 17/12/2026: Quản trị doanh nghiệp có toàn quyền trên web — xem và thao tác mọi màn tuyển dụng
 * (backend vốn đã cho COMPANY_ADMIN gọi các API này). Riêng "Việc của tôi" và "Kết quả tuyển dụng" giữ
 * theo vai trò vì nội dung tính theo người / phòng ban; Quản trị dùng màn Tổng quan thay thế.
 */
const OPERATION_ROLES = ["RECRUITER", "HIRING_MANAGER", "COMPANY_ADMIN"] as const;

export default function AppRoutes() {
    return <Routes>
        <Route path="/careers" element={<PublicLayout />}>
            <Route index element={<CompanyJobsPage />} />
            {/* C01 · Trang tuyển dụng (giới thiệu) — nội dung soạn ở A09/A10. */}
            <Route path="home" element={<CareersLandingPage />} />
            <Route path="jobs/:jobId" element={<JobDetailApplyPage />} />
            {/* C09/C10: biểu mẫu ứng tuyển (tự chuyển tới đăng nhập nếu chưa đăng nhập). */}
            <Route path="jobs/:jobId/apply" element={<ApplyJobPage />} />
        </Route>

        <Route element={<GuestRoute />}>
            <Route path="/login" element={<LoginPage />} />
            <Route path="/register" element={<RegisterPage />} />
            <Route path="/verify-email" element={<VerifyEmailPage />} />
            <Route path="/forgot-password" element={<ForgotPasswordPage />} />
            <Route path="/reset-password" element={<ResetPasswordPage />} />
            <Route path="/oauth2/callback" element={<OAuth2CallbackPage />} />
            {/* Nhận lời mời từ email A04 — người được mời chưa đăng nhập. */}
            <Route path="/invite/:token" element={<AcceptInvitePage />} />
        </Route>

        <Route element={<ProtectedRoute />}>
            <Route element={<RoleShell />}>
                <Route path="/notifications" element={<NotificationsPage />} />
                <Route path="/settings" element={<AccountSettingsPage />} />


                <Route element={<RoleRoute allow={["RECRUITER", "HIRING_MANAGER"]} />}>
                    {/* R01 / H01 "Việc của tôi" */}
                    <Route path="/my-work" element={<MyWorkPage />} />
                </Route>

                <Route element={<RoleRoute allow={[...OPERATION_ROLES]} />}>
                    <Route path="/recruitment" element={<RecruitmentPage />} />
                    <Route path="/recruitment/requisitions" element={<RecruitmentPage />} />
                    <Route path="/recruitment/requisitions/:id" element={<RequisitionDetailPage />} />
                    <Route path="/recruitment/postings" element={<RecruitmentPage />} />
                    <Route path="/recruitment/postings/:id" element={<PostingHubPage />} />
                    <Route path="/candidates/:candidateId/applications/:applicationId" element={<CandidateApplicationDetailPage />} />
                    <Route path="/candidates/:candidateId/applications/:applicationId/evaluate" element={<EvaluationFormPage />} />
                    <Route path="/applications" element={<ApplicationsPage />} />
                    <Route path="/interviews" element={<InterviewSchedulePage />} />
                    {/* R21: chi tiết buổi phỏng vấn (HR và đại diện phòng ban). */}
                    <Route path="/interviews/:id" element={<InterviewDetailPage />} />
                    <Route path="/evaluations" element={<EvaluationsPage />} />
                    <Route path="/interviews/:interviewId/result" element={<InterviewsPage />} />
                    <Route path="/offers" element={<OffersPage />} />
                </Route>

                {/* H05: Đại diện phòng ban (và Quản trị, chọn phòng ban trên form) tạo / sửa yêu cầu tuyển dụng. */}
                <Route element={<RoleRoute allow={["HIRING_MANAGER", "COMPANY_ADMIN"]} />}>
                    <Route path="/recruitment/requisitions/new" element={<RequisitionFormPage />} />
                    <Route path="/recruitment/requisitions/:id/edit" element={<RequisitionFormPage />} />
                </Route>

                <Route element={<RoleRoute allow={["HIRING_MANAGER"]} />}>
                    {/* H16, H17: Kết quả tuyển dụng của phòng (không có lương). */}
                    <Route path="/results" element={<ResultsPage />} />
                    <Route path="/results/:id" element={<PositionResultPage />} />
                </Route>

                {/* Tao va so sanh la thao tac cua HR; chi tiet offer thi moi role noi bo deu xem duoc. */}
                <Route element={<RoleRoute allow={["RECRUITER", "COMPANY_ADMIN"]} />}>
                    <Route path="/offers/compare" element={<CandidateComparisonPage />} />
                    {/* R18: lên lịch phỏng vấn cho 1 hồ sơ (Tôi chọn giờ / Để ứng viên chọn). */}
                    <Route path="/interviews/schedule/:applicationId" element={<ScheduleInterviewPage />} />
                    {/* R07/R08: tạo / sửa việc làm từ yêu cầu tuyển dụng (trang). */}
                    <Route path="/recruitment/postings/new" element={<PostingFormPage />} />
                    <Route path="/recruitment/postings/:id/edit" element={<PostingFormPage />} />
                    <Route path="/offers/create" element={<OfferCreatePage />} />
                    <Route path="/offers/:id/edit" element={<OfferCreatePage />} />
                </Route>

                <Route element={<RoleRoute allow={[...OPERATION_ROLES]} />}>
                    <Route path="/offers/:id" element={<OfferDetailPage />} />
                </Route>

                {/* A07: Chuyên viên tuyển dụng và Quản trị doanh nghiệp sửa danh mục (quyền chốt 16/11/2026). */}
                <Route element={<RoleRoute allow={["RECRUITER", "COMPANY_ADMIN"]} />}>
                    <Route path="/masterdata" element={<MasterDataPage />} />
                    <Route path="/masterdata/:key" element={<CatalogDetailPage />} />
                </Route>

                <Route element={<RoleRoute allow={["COMPANY_ADMIN"]} />}>
                    {/* A01, A02: Tổng quan — chỉ số liệu tổng hợp. */}
                    <Route path="/dashboard" element={<CompanyOverviewPage />} />
                    <Route path="/dashboard/departments/:id" element={<DepartmentOverviewPage />} />
                    <Route path="/admin/users" element={<UsersPage />} />
                    <Route path="/admin/users/invite" element={<InviteUserPage />} />
                    <Route path="/admin/users/roles" element={<RolesPage />} />
                    <Route path="/admin/users/:id" element={<UserDetailPage />} />
                    <Route path="/admin/company" element={<CompanyPage />} />
                    {/* A09, A10: soạn trang tuyển dụng (bản nháp + xuất bản). */}
                    <Route path="/admin/careers" element={<CareersEditorPage />} />
                    <Route path="/audit-logs" element={<AuditLogPage />} />
                </Route>

                <Route element={<RoleRoute allow={["CANDIDATE"]} />}>
                    <Route path="/my-profile" element={<CandidateProfilePage />} />
                    {/* Danh sách việc làm của ứng viên dùng chung trang công khai C02. */}
                    <Route path="/jobs" element={<Navigate to="/careers" replace />} />
                    <Route path="/my-home" element={<CandidateHomePage />} />
                    <Route path="/my-applications" element={<MyApplicationsPage />} />
                    <Route path="/my-applications/:id" element={<MyApplicationDetailPage />} />
                    <Route path="/my-interviews" element={<CandidateInterviewsPage />} />
                    {/* C13 chọn khung giờ đã bỏ (lịch 1 giờ cố định, 04/11/2026) — link cũ trong email/thông báo chuyển về C14. */}
                    <Route path="/my-interviews/choose/:applicationId" element={<Navigate to="/my-interviews" replace />} />
                    <Route path="/my-offers" element={<CandidateOffersPage />} />
                    <Route path="/my-offers/:id" element={<OfferCandidateViewPage />} />
                </Route>
            </Route>
        </Route>

        {/* Đường dẫn mặc định (và đường dẫn lạ) luôn mở trang chủ công ty C01 — kể cả khi đã đăng nhập.
            Sau khi đăng nhập: ứng viên về C01, vai trò nội bộ vào trang chính (afterLoginRoute). */}
        <Route path="/" element={<Navigate to="/careers/home" replace />} />
        <Route path="*" element={<Navigate to="/careers/home" replace />} />
    </Routes>;
}
