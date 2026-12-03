import { useEffect, useState } from "react";
import { Button, Spin } from "antd";
import { CalendarOutlined, FileTextOutlined, MailOutlined, RocketOutlined, StarOutlined } from "@ant-design/icons";
import dayjs from "dayjs";
import { useNavigate } from "react-router-dom";
import { getOpenPostings } from "../../recruitment/recruitmentApi";
import type { JobPostingResponse } from "../../recruitment/types";
import { useAppSelector } from "../../../app/hooks";
import { salaryText } from "../../public/jobFormat";
import { relativeTime } from "../../../app/datetime";
import { InlineNotice } from "../../../components/ui/designKit";
import CandidateStageTag from "../components/CandidateStageTag";
import StagePath from "../components/StagePath";
import { awaitingReply, groupOf, todoOf, useCandidatePortal } from "../useCandidatePortal";

/**
 * C20 · Tổng quan (ứng viên): Việc cần làm · Phỏng vấn sắp tới · Đơn gần đây · Việc làm gợi ý, bày dạng ô lớn nhỏ.
 * "Việc làm gợi ý" = việc làm đang mở mà bạn chưa ứng tuyển, mới đăng trước (chưa có gợi ý theo hồ sơ).
 */
const WEEKDAY = ["Chủ Nhật", "Thứ Hai", "Thứ Ba", "Thứ Tư", "Thứ Năm", "Thứ Sáu", "Thứ Bảy"];
const JOB_TONES = ["cx-violet", "cx-coral", "cx-sky", "cx-lime"];

export default function CandidateHomePage() {
    const navigate = useNavigate();
    const fullName = useAppSelector((s) => s.auth.user?.fullName ?? "");
    const { loading, failed, applications, interviews, offers, reload } = useCandidatePortal();
    const [jobs, setJobs] = useState<JobPostingResponse[] | null>(null);

    useEffect(() => {
        getOpenPostings().then((r) => setJobs(r.data)).catch(() => setJobs([]));
    }, []);

    if (loading) return <div style={{ padding: 80, textAlign: "center" }}><Spin /></div>;

    const firstName = fullName.trim().split(/\s+/).pop() ?? "";
    const now = dayjs();
    const todos = applications
        .map((a) => ({ app: a, todo: todoOf(a, interviews, offers) }))
        .filter((x): x is { app: typeof x.app; todo: NonNullable<typeof x.todo> } => x.todo != null)
        .sort((a, b) => dayjs(a.todo.due ?? "2999-01-01").valueOf() - dayjs(b.todo.due ?? "2999-01-01").valueOf());
    const nextIv = interviews
        .filter((iv) => iv.status !== "CANCELLED" && iv.status !== "NO_SHOW" && iv.status !== "CANDIDATE_DECLINED" && dayjs(iv.scheduledAt).isAfter(now))
        .sort((a, b) => dayjs(a.scheduledAt).valueOf() - dayjs(b.scheduledAt).valueOf())[0];
    const nextIvApp = nextIv ? applications.find((a) => a.id === nextIv.applicationId) : undefined;
    const appliedJobIds = new Set(applications.map((a) => a.jobPostingId));
    const suggested = (jobs ?? []).filter((j) => !appliedJobIds.has(j.id))
        .sort((a, b) => dayjs(b.publishedAt ?? 0).valueOf() - dayjs(a.publishedAt ?? 0).valueOf()).slice(0, 4);
    const stats = [
        { tone: "cx-lime", icon: <FileTextOutlined />, label: "Đơn đang xử lý", n: applications.filter((a) => groupOf(a) === "ACTIVE").length, to: "/my-applications" },
        { tone: "cx-violet", icon: <CalendarOutlined />, label: "Phỏng vấn sắp tới", n: interviews.filter((iv) => iv.status !== "CANCELLED" && dayjs(iv.scheduledAt).isAfter(now)).length, to: "/my-interviews" },
        { tone: "cx-coral", icon: <MailOutlined />, label: "Thư mời chờ phản hồi", n: offers.filter(awaitingReply).length, to: "/my-offers" },
    ];

    return (
        <div className="cx-stack" style={{ gap: 20 }}>
            <div className="cx-banner">
                <div className="cx-label">{WEEKDAY[now.day()]} · {now.format("DD/MM/YYYY")}</div>
                <div className="ats-title">{firstName ? `Chào ${firstName}, hôm nay là ngày của bạn.` : "Tổng quan"}</div>
            </div>
            {failed && (
                <InlineNotice tone="danger" action={<Button onClick={reload}>Thử lại</Button>}>
                    Không tải được đơn ứng tuyển. Kiểm tra kết nối mạng rồi thử lại.
                </InlineNotice>
            )}

            <div className="cx-bento">
                <div className="cx-tile cx-hero cx-c7">
                    <CalendarOutlined className="cx-shape" />
                    <span className="cx-label">Phỏng vấn tiếp theo</span>
                    {nextIv ? (<>
                        <div className="cx-num">{dayjs(nextIv.scheduledAt).format("HH:mm")}</div>
                        <div className="cx-big">{nextIvApp?.jobTitle ?? "Phỏng vấn"}</div>
                        <span>
                            {WEEKDAY[dayjs(nextIv.scheduledAt).day()]}, {dayjs(nextIv.scheduledAt).format("DD/MM/YYYY")}
                            {" · "}{nextIv.format === "ONLINE" ? "Trực tuyến" : "Tại văn phòng"}
                        </span>
                        <div className="cx-row">
                            <Button type="primary" size="large" onClick={() => navigate("/my-interviews")}>Xem lịch phỏng vấn</Button>
                            {nextIv.format === "ONLINE" && nextIv.meetingLink && (
                                <Button size="large" href={nextIv.meetingLink} target="_blank" rel="noreferrer">Vào phòng họp</Button>
                            )}
                        </div>
                    </>) : <div className="cx-big">Chưa có lịch phỏng vấn nào.</div>}
                </div>

                <div className="cx-tile cx-glass cx-c5">
                    <span className="cx-label">Việc cần làm</span>
                    {!failed && todos.length === 0 && <span>Bạn không có việc gì cần làm lúc này.</span>}
                    {todos.map(({ app, todo }) => (
                        <div key={app.id} className="cx-between">
                            <div style={{ display: "flex", flexDirection: "column", minWidth: 0 }}>
                                <b>{todo.text}</b>
                                <span style={{ fontSize: 12, opacity: 0.7 }}>{app.jobTitle}</span>
                            </div>
                            <Button type="primary" onClick={() => navigate(todo.to)}>{todo.actionLabel}</Button>
                        </div>
                    ))}
                </div>

                {stats.map((s) => (
                    <div key={s.label} className={`cx-tile cx-click ${s.tone} cx-c4`} onClick={() => navigate(s.to)}>
                        <span className="cx-shape">{s.icon}</span>
                        <span className="cx-label">{s.label}</span>
                        <div className="cx-num">{s.n}</div>
                    </div>
                ))}

                <div className="cx-tile cx-glass cx-c12">
                    <div className="cx-between">
                        <span className="cx-label">Hành trình của bạn</span>
                        <Button type="link" onClick={() => navigate("/my-applications")}>Xem tất cả đơn</Button>
                    </div>
                    {!failed && applications.length === 0 && (
                        <div className="cx-between">
                            <span>Bạn chưa ứng tuyển vị trí nào.</span>
                            <Button type="primary" onClick={() => navigate("/careers")}>Tìm việc làm</Button>
                        </div>
                    )}
                    {applications.slice(0, 3).map((a) => (
                        <div key={a.id} className="cx-stack cx-click" style={{ gap: 10 }} onClick={() => navigate(`/my-applications/${a.id}`)}>
                            <div className="cx-between"><span className="cx-big">{a.jobTitle}</span><CandidateStageTag app={a} /></div>
                            <StagePath app={a} />
                        </div>
                    ))}
                </div>
            </div>

            <div className="cx-marquee" aria-hidden="true">
                <div>{"✦ Cơ hội mới đang chờ bạn   ✦ Khám phá vị trí đang tuyển   ".repeat(8)}</div>
            </div>

            <div className="cx-between">
                <span className="cx-big">Việc làm gợi ý</span>
                <Button type="link" onClick={() => navigate("/careers")}>Xem tất cả việc làm</Button>
            </div>
            {jobs == null ? <Spin /> : suggested.length === 0 ? <span>Chưa có việc làm mới.</span> : (
                <div className="cx-bento">
                    {suggested.map((j, i) => (
                        <div key={j.id} className={`cx-tile cx-click ${JOB_TONES[i % JOB_TONES.length]} cx-c6`} onClick={() => navigate(`/careers/jobs/${j.id}`)}>
                            {i % 2 ? <RocketOutlined className="cx-shape" /> : <StarOutlined className="cx-shape" />}
                            {j.departmentName && <span className="cx-chip">{j.departmentName}</span>}
                            <span className="cx-big">{j.title}</span>
                            <span>{[j.workLocationName, j.employmentTypeName].filter(Boolean).join(" · ")}</span>
                            <div className="cx-between"><b style={{ fontSize: 20 }}>{salaryText(j.salaryMin, j.salaryMax)}</b><span>{relativeTime(j.publishedAt)}</span></div>
                        </div>
                    ))}
                </div>
            )}
        </div>
    );
}
