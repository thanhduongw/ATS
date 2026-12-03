import { useMemo, useState, type ReactNode } from "react";
import { Layout } from "antd";
import { AppstoreOutlined, CalendarOutlined, FileTextOutlined, MailOutlined, UserOutlined } from "@ant-design/icons";
import { Outlet, useLocation, useNavigate } from "react-router-dom";
import { COLORS } from "../app/theme";
import { awaitingReply, needsConfirm, useCandidatePortal } from "../features/candidate/useCandidatePortal";
import CandidateSkin from "../app/CandidateSkin";
import SiteHeader from "./SiteHeader";
import type { CandidateShellContext } from "./candidateShell";

const { Content } = Layout;

interface Item {
    to: string;
    label: string;
    icon: ReactNode;
    /** Số việc cần ứng viên phản hồi (đỏ). */
    badge?: number;
}

/**
 * Khung khu ứng viên (C20 và các trang C11–C19) — KHÁC khung nội bộ của admin/HR/phòng ban:
 * header website (Trang chủ · Việc làm, chuông, menu tài khoản) + thanh điều hướng nổi + nội dung căn giữa, cuộn tự nhiên.
 * Menu gọn 5 mục (quyết định 13/11/2026): Thông báo mở từ chuông; Quyền riêng tư, Đăng xuất ở menu tài khoản.
 */
export default function CandidateLayout() {
    const navigate = useNavigate();
    const { pathname } = useLocation();
    // Số trên menu đổi sau khi ứng viên trả lời lịch / thư mời → tải lại mỗi lần đổi trang.
    const [badgeTick, setBadgeTick] = useState(0);
    const { interviews, offers } = useCandidatePortal(`${pathname}#${badgeTick}`);
    // Trang con bật "trần" (useBareCandidatePage) → chỉ header website, nội dung trải hết chiều ngang.
    const [bare, setBare] = useState(false);
    const shell = useMemo<CandidateShellContext>(() => ({ setBare, refreshBadges: () => setBadgeTick((t) => t + 1) }), []);

    const items: Item[] = [
        { to: "/my-home", label: "Tổng quan", icon: <AppstoreOutlined /> },
        { to: "/my-applications", label: "Đơn ứng tuyển", icon: <FileTextOutlined /> },
        { to: "/my-interviews", label: "Lịch phỏng vấn", icon: <CalendarOutlined />, badge: interviews.filter(needsConfirm).length },
        { to: "/my-offers", label: "Thư mời nhận việc", icon: <MailOutlined />, badge: offers.filter(awaitingReply).length },
        { to: "/my-profile", label: "Hồ sơ của tôi", icon: <UserOutlined /> },
    ];
    const activeOf = (to: string) => pathname === to || pathname.startsWith(`${to}/`);

    return (
        <CandidateSkin><Layout style={{ minHeight: "100vh", background: COLORS.body }}>
            <SiteHeader />
            {/* Một cây duy nhất: đổi "trần" chỉ ẩn menu, không dựng lại trang con (tránh tải lại vòng lặp). */}
            <Content style={bare ? { overflowX: "clip" } : undefined}>
                <div className={bare ? undefined : "candidate-shell"}>
                    {bare ? null : (
                        <nav className="cx-dock" aria-label="Khu ứng viên">
                            {items.map((it) => (
                                <button key={it.to} type="button" onClick={() => navigate(it.to)} aria-current={activeOf(it.to) ? "page" : undefined}>
                                    {it.icon}{it.label}
                                    {it.badge ? <span className="cx-badge" aria-label={`${it.badge} việc cần phản hồi`}>{it.badge}</span> : null}
                                </button>
                            ))}
                        </nav>
                    )}
                    <main style={{ minWidth: 0 }}>
                        <Outlet context={shell} />
                    </main>
                </div>
            </Content>
        </Layout></CandidateSkin>
    );
}
