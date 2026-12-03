import { useState } from "react";
import { Button, Spin } from "antd";
import dayjs from "dayjs";
import { useNavigate } from "react-router-dom";
import { ScreenTitle } from "../../../components/ui/designKit";
import ListPage, { StatusTabs } from "../../../components/ui/listKit";
import { SearchOutlined, FileTextOutlined } from "@ant-design/icons";
import { CandidateEmpty, CandidateLoadError } from "../components/CandidateState";
import CandidateStageTag from "../components/CandidateStageTag";
import StagePath from "../components/StagePath";
import { groupOf, todoOf, useCandidatePortal, type AppGroup } from "../useCandidatePortal";

/**
 * C11 · Đơn ứng tuyển (ứng viên): tab Tất cả · Đang xử lý · Có thư mời · Đã đóng; cột "Việc cần làm".
 * C32 trống: "Bạn chưa ứng tuyển vị trí nào" + "Tìm việc làm". C33 lỗi tải: báo lỗi + "Thử lại", không hiện số 0.
 * Rút đơn nằm ở trang chi tiết đơn (C12). Khu ứng viên cuộn tự nhiên (13/11/2026): mỗi đơn là một thẻ.
 */
type Tab = "ALL" | AppGroup;

export default function MyApplicationsPage() {
    const navigate = useNavigate();
    const { loading, failed, applications, interviews, offers, reload } = useCandidatePortal();
    const [tab, setTab] = useState<Tab>("ALL");

    if (loading) return <div style={{ padding: 80, textAlign: "center" }}><Spin /></div>;

    if (failed) {
        return (
            <ListPage title="Đơn ứng tuyển">
                <CandidateLoadError onRetry={reload} />
            </ListPage>
        );
    }

    if (applications.length === 0) {
        return (
            <ListPage title="Đơn ứng tuyển">
                <CandidateEmpty icon={<FileTextOutlined />} title="Bạn chưa ứng tuyển vị trí nào"
                    action={<Button type="primary" size="large" icon={<SearchOutlined />} onClick={() => navigate("/careers")}>Tìm việc làm</Button>} />
            </ListPage>
        );
    }

    const count = (g: AppGroup) => applications.filter((a) => groupOf(a) === g).length;
    const rows = tab === "ALL" ? applications : applications.filter((a) => groupOf(a) === tab);

    return (
        <div className="cx-stack">
            <ScreenTitle title="Đơn ứng tuyển" />
            <StatusTabs<Tab>
                active={tab}
                onChange={setTab}
                items={[
                    { key: "ALL", label: "Tất cả", count: applications.length },
                    { key: "ACTIVE", label: "Đang xử lý", count: count("ACTIVE") },
                    { key: "OFFER", label: "Có thư mời", count: count("OFFER") },
                    { key: "CLOSED", label: "Đã đóng", count: count("CLOSED") },
                ]}
            />
            {rows.length === 0 && <div className="cx-tile cx-glass">Không có đơn nào trong mục này</div>}
            {rows.map((a) => {
                const t = todoOf(a, interviews, offers);
                return (
                    <div key={a.id} className="cx-tile cx-click cx-glass" onClick={() => navigate(`/my-applications/${a.id}`)}>
                        <div className="cx-between">
                            <div>
                                <div className="cx-big" style={{ fontSize: 26 }}>{a.jobTitle ?? `Đơn #${a.id}`}</div>
                                <span style={{ opacity: 0.7 }}>{[a.departmentName, `Nộp ${dayjs(a.appliedAt).format("DD/MM/YYYY")}`].filter(Boolean).join(" · ")}</span>
                            </div>
                            <CandidateStageTag app={a} />
                        </div>
                        <StagePath app={a} />
                        <div className="cx-between">
                            <b>{t?.text ?? ""}</b>
                            <Button
                                size="large"
                                type={t ? "primary" : "default"}
                                onClick={(e) => { e.stopPropagation(); navigate(t?.to ?? `/my-applications/${a.id}`); }}
                            >
                                {t?.actionLabel ?? "Xem chi tiết"}
                            </Button>
                        </div>
                    </div>
                );
            })}
        </div>
    );
}
