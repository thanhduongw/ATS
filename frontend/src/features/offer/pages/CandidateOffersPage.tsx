import { Button, Spin } from "antd";
import { MailOutlined } from "@ant-design/icons";
import dayjs from "dayjs";
import { useNavigate } from "react-router-dom";
import type { CandidateOfferResponse } from "../types";
import type { StatusTone } from "../../../app/theme";
import { formatMoney } from "../../../app/money";
import { Panel, ScreenTitle } from "../../../components/ui/designKit";
import StatusTag from "../../../components/ui/StatusTag";
import { CandidateEmpty, CandidateLoadError } from "../../candidate/components/CandidateState";
import { awaitingReply, useCandidatePortal } from "../../candidate/useCandidatePortal";

/**
 * C15 · Thư mời nhận việc (ứng viên): thư đang chờ phản hồi là thẻ lớn ở trên (hạn, ngày bắt đầu, lương đề xuất),
 * các thư đã phản hồi / hết hạn là thẻ gọn bên dưới (chữ mờ, icon xám) — như HTML.
 */
const CLOSED_VIEW: Record<string, { label: string; tone: StatusTone }> = {
    ACCEPTED: { label: "Đã nhận việc", tone: "success" },
    DECLINED: { label: "Đã từ chối", tone: "neutral" },
    EXPIRED: { label: "Đã hết hạn", tone: "warning" },
    APPROVED: { label: "Đã hết hạn", tone: "warning" },
};
const PAY_SUFFIX: Record<string, string> = { MONTHLY: "/tháng", YEARLY: "/năm" };

export default function CandidateOffersPage() {
    const navigate = useNavigate();
    const { loading, failed, offers, applications, reload } = useCandidatePortal();

    if (loading) return <div style={{ padding: 80, textAlign: "center" }}><Spin /></div>;

    const visible = offers.filter((o) => ["APPROVED", "ACCEPTED", "DECLINED", "EXPIRED"].includes(o.status));
    const pending = visible.filter(awaitingReply)
        .sort((a, b) => dayjs(a.responseDeadline ?? "2999-01-01").valueOf() - dayjs(b.responseDeadline ?? "2999-01-01").valueOf());
    const others = visible.filter((o) => !awaitingReply(o)).sort((a, b) => dayjs(b.createdAt).valueOf() - dayjs(a.createdAt).valueOf());
    const deptOf = (o: CandidateOfferResponse) => applications.find((a) => a.id === o.applicationId)?.departmentName;

    return (
        <div className="cx-stack">
            <ScreenTitle title="Thư mời nhận việc" />
            {failed && <Panel><CandidateLoadError onRetry={reload} /></Panel>}
            {!failed && visible.length === 0 && (
                <Panel><CandidateEmpty icon={<MailOutlined />} title="Bạn chưa nhận được thư mời nhận việc nào" /></Panel>
            )}

            <div className="cx-bento">
                {pending.map((o) => (
                    <div key={o.id} className="cx-tile cx-click cx-lime cx-c12" onClick={() => navigate(`/my-offers/${o.id}`)}>
                        <MailOutlined className="cx-shape" />
                        <span className="cx-chip">
                            Chờ bạn phản hồi{o.responseDeadline ? ` · hạn ${dayjs(o.responseDeadline).format("HH:mm DD/MM/YYYY")}` : ""}
                        </span>
                        <span className="cx-big" style={{ fontSize: 32 }}>{o.jobTitle ?? "Thư mời nhận việc"}</span>
                        <div className="cx-num">{formatMoney(o.salaryOffered)}<span style={{ fontSize: 18 }}>{PAY_SUFFIX[o.payFrequency ?? "MONTHLY"] ?? ""}</span></div>
                        <div className="cx-between">
                            <b>Bắt đầu {dayjs(o.startDate).format("DD/MM/YYYY")}</b>
                            <Button type="default" size="large">Xem thư mời</Button>
                        </div>
                    </div>
                ))}

                {others.map((o) => (
                    <div key={o.id} className="cx-tile cx-click cx-glass cx-c6" onClick={() => navigate(`/my-offers/${o.id}`)}>
                        <MailOutlined className="cx-shape" />
                        <div><StatusTag {...(CLOSED_VIEW[o.status] ?? CLOSED_VIEW.EXPIRED)} /></div>
                        <span className="cx-big">{o.jobTitle ?? "Thư mời nhận việc"}</span>
                        <span style={{ opacity: 0.7 }}>{[deptOf(o), dayjs(o.createdAt).format("DD/MM/YYYY")].filter(Boolean).join(" · ")}</span>
                    </div>
                ))}
            </div>
        </div>
    );
}
