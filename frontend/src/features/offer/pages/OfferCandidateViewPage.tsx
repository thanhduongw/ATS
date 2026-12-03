import { useCallback, useEffect, useState } from "react";
import { useLocation, useNavigate, useParams } from "react-router-dom";
import { App, Button, Checkbox, Input, Radio, Result, Spin } from "antd";
import {
    CalendarOutlined, CheckCircleOutlined, CheckOutlined, DownloadOutlined, LeftOutlined, RocketOutlined, WalletOutlined,
} from "@ant-design/icons";
import { saveAs } from "file-saver";
import dayjs from "dayjs";
import type { AxiosError } from "axios";
import { acceptOffer, declineOffer, getMyOfferPdf, getMyOffers, getOfferById } from "../offerCandidateApi";
import type { ApiMessageResponse, CandidateOfferResponse } from "../types";
import { getCatalogItems } from "../../masterdata/masterdataApi";
import type { CatalogItem } from "../../masterdata/types";
import { getPublicCompany } from "../../public/publicApi";
import { downloadIcs } from "../../interview/ics";
import { useAppSelector } from "../../../app/hooks";
import { COLORS } from "../../../app/theme";
import { formatMoney } from "../../../app/money";
import { InlineNotice, SmallDialog } from "../../../components/ui/designKit";
import StatusTag from "../../../components/ui/StatusTag";
import { useBareCandidatePage, useCandidateShell } from "../../../layouts/candidateShell";
import { SHOW_CALENDAR_FILE } from "../../../app/featureFlags";

/**
 * C16 · Chi tiết thư mời (ô điều khoản lớn nhỏ) · C21 chấp nhận kèm ô "Tôi đã đọc và đồng ý" ·
 * C22 từ chối kèm lý do · C23 chào mừng gia nhập sau khi chấp nhận.
 * Lý do từ chối: 5 lựa chọn theo HTML; gửi kèm mã lý do của danh mục "Lý do từ chối" nếu khớp tên
 * (lương, địa điểm), còn lại dùng "Ứng viên tự rút hồ sơ" và ghi lựa chọn vào ghi chú.
 * Tải thư mời PDF ở khung "Phản hồi thư mời" và ở màn chào mừng.
 * Giờ có mặt ngày đầu tiên (startTime) do HR nhập ở R24; chưa nhập thì chỉ hiện ngày (lịch .ics mặc định 08:30).
 */
const WEEKDAY_FULL = ["Chủ Nhật", "Thứ Hai", "Thứ Ba", "Thứ Tư", "Thứ Năm", "Thứ Sáu", "Thứ Bảy"];
const PAY_SUFFIX: Record<string, string> = { MONTHLY: " / tháng", YEARLY: " / năm" };
const DECLINE_CHOICES = [
    { key: "OTHER_OFFER", label: "Đã nhận thư mời khác", match: "công ty khác" },
    { key: "SALARY", label: "Mức lương chưa phù hợp", match: "lương" },
    { key: "LOCATION", label: "Địa điểm / hình thức làm việc", match: "địa điểm" },
    { key: "PERSONAL", label: "Lý do cá nhân", match: null },
    { key: "OTHER", label: "Khác", match: null },
] as const;
type DeclineKey = (typeof DECLINE_CHOICES)[number]["key"];

const longDate = (v: string) => `${WEEKDAY_FULL[dayjs(v).day()]}, ${dayjs(v).format("DD/MM/YYYY")}`;
/** "Thứ Hai, 16/11/2026 · 08:30" — giờ có mặt chỉ hiện khi HR đã nhập (startTime). */
const firstDay = (date: string, time?: string | null) => `${longDate(date)}${time ? ` · ${time.slice(0, 5)}` : ""}`;

export default function OfferCandidateViewPage() {
    const { id } = useParams();
    const location = useLocation();
    const navigate = useNavigate();
    const { message } = App.useApp();
    const fullName = useAppSelector((s) => s.auth.user?.fullName ?? "");
    const firstName = fullName.trim().split(/\s+/).pop() ?? "";

    const [offer, setOffer] = useState<CandidateOfferResponse | null>(null);
    const [loading, setLoading] = useState(true);
    const [error, setError] = useState<"forbidden" | "notfound" | null>(null);
    const [company, setCompany] = useState<string>("");
    const [locations, setLocations] = useState<CatalogItem[]>([]);
    const [reasons, setReasons] = useState<CatalogItem[]>([]);
    const [acceptOpen, setAcceptOpen] = useState(false);
    const [agree, setAgree] = useState(false);
    const [declineOpen, setDeclineOpen] = useState(false);
    const [declineKey, setDeclineKey] = useState<DeclineKey | null>(null);
    const [note, setNote] = useState("");
    const [busy, setBusy] = useState(false);
    const [downloading, setDownloading] = useState(false);

    const load = useCallback(async () => {
        if (!id) return;
        try {
            const byApplication = location.pathname.startsWith("/offers/candidate/");
            const r = byApplication ? await getMyOffers(Number(id)) : await getOfferById(Number(id));
            const loaded = Array.isArray(r.data) ? r.data[0] : r.data;
            if (!loaded) setError("notfound");
            else { setOffer(loaded); setError(null); }
        } catch (err) {
            const e = err as AxiosError<ApiMessageResponse>;
            if (e.response?.status === 403) setError("forbidden");
            else if (e.response?.status === 404) setError("notfound");
            else message.error(e.response?.data?.message ?? "Không tải được thư mời nhận việc");
        } finally { setLoading(false); }
    }, [id, location.pathname, message]);

    useEffect(() => { void load(); }, [load]);
    // C23 toàn màn như HTML: ẩn menu trái của khung ứng viên.
    useBareCandidatePage(offer?.status === "ACCEPTED");
    const shell = useCandidateShell();
    useEffect(() => {
        getPublicCompany().then((r) => setCompany(r.data.name)).catch(() => undefined);
        getCatalogItems("/masterdata/work-locations").then((r) => setLocations(r.data)).catch(() => undefined);
        getCatalogItems("/masterdata/rejection-reasons").then((r) => setReasons(r.data)).catch(() => undefined);
    }, []);

    if (loading) return <div style={{ textAlign: "center", padding: 80 }}><Spin /></div>;
    if (error === "forbidden") return <Result status="403" title="Không có quyền" subTitle="Đây không phải thư mời của bạn." />;
    if (error === "notfound" || !offer) return <Result status="404" title="Không tìm thấy" subTitle="Thư mời không tồn tại hoặc đã bị xoá." />;

    const deadline = offer.responseDeadline ? dayjs(offer.responseDeadline) : null;
    const expired = offer.status === "EXPIRED" || (offer.status === "APPROVED" && !!deadline && deadline.isBefore(dayjs()));
    const pending = offer.status === "APPROVED" && !expired;
    const daysLeft = deadline ? deadline.startOf("day").diff(dayjs().startOf("day"), "day") : null;
    const workplace = offer.workLocationId != null ? String(locations.find((l) => l.id === offer.workLocationId)?.name ?? "") : "";
    const pay = PAY_SUFFIX[offer.payFrequency ?? "MONTHLY"] ?? "";
    const benefits = (offer.benefits ?? "").split("\n").map((s) => s.trim()).filter(Boolean);

    const downloadPdf = async () => {
        setDownloading(true);
        try {
            const res = await getMyOfferPdf(offer.id);
            saveAs(res.data, `thu-moi-${(offer.jobTitle ?? "nhan-viec").replace(/[\\/:*?"<>|]/g, "-")}.pdf`);
        } catch {
            message.error("Không tải được thư mời PDF, vui lòng thử lại");
        } finally { setDownloading(false); }
    };

    const accept = async () => {
        setBusy(true);
        try {
            await acceptOffer(offer.id);
            setAcceptOpen(false);
            await load();
            shell?.refreshBadges();
        } catch (err) {
            const e = err as AxiosError<ApiMessageResponse>;
            message.error(e.response?.data?.message ?? "Không chấp nhận được thư mời");
        } finally { setBusy(false); }
    };

    const decline = async () => {
        const choice = DECLINE_CHOICES.find((c) => c.key === declineKey);
        if (!choice) return;
        // Gắn vào mục khớp trong danh mục "Lý do từ chối" (để thống kê) nếu có; lời ứng viên chọn luôn ghi ở ghi chú,
        // vì danh mục của công ty không có sẵn mọi lý do của ứng viên (vd. "Lý do cá nhân").
        const matched = choice.match ? reasons.find((r) => String(r.name).toLowerCase().includes(choice.match!)) : undefined;
        setBusy(true);
        try {
            await declineOffer(offer.id, {
                declineReasonId: matched?.id ?? null,
                note: [choice.label, note.trim() || null].filter(Boolean).join(": "),
            });
            setDeclineOpen(false);
            message.success("Đã gửi phản hồi từ chối");
            await load();
            shell?.refreshBadges();
        } catch (err) {
            const e = err as AxiosError<ApiMessageResponse>;
            message.error(e.response?.data?.message ?? "Không từ chối được thư mời");
        } finally { setBusy(false); }
    };

    const tones = ["cx-sky", "cx-cream", "cx-coral", "cx-glass", "cx-violet", "cx-glass"];
    const facts = [
        { label: "Thử việc", value: `${offer.probationMonths} tháng` },
        { label: "Hợp đồng", value: offer.contractTypeName },
        offer.annualLeaveDays != null ? { label: "Nghỉ phép", value: `${offer.annualLeaveDays} ngày / năm` } : null,
        workplace ? { label: "Nơi làm việc", value: workplace } : null,
        offer.reportingManager ? { label: "Báo cáo cho", value: offer.reportingManager } : null,
        deadline ? { label: "Hạn phản hồi", value: deadline.format("HH:mm DD/MM/YYYY") } : null,
    ].filter((f): f is { label: string; value: string } => f != null);

    const terms = (
        <div className="cx-bento">
            <div className="cx-tile cx-lime cx-c8">
                <WalletOutlined className="cx-shape" />
                <span className="cx-label">Lương gộp</span>
                <div className="cx-num">{formatMoney(offer.salaryOffered)}<span style={{ fontSize: 18 }}>{pay}</span></div>
                {!!offer.allowance && <b>Phụ cấp {formatMoney(offer.allowance)}{pay}</b>}
                {offer.performanceBonus && <b>Thưởng hiệu suất: {offer.performanceBonus}</b>}
            </div>
            <div className="cx-tile cx-violet cx-c4">
                <CalendarOutlined className="cx-shape" />
                <span className="cx-label">Ngày bắt đầu</span>
                <div className="cx-num">{dayjs(offer.startDate).format("DD/MM")}</div>
                <b>{firstDay(offer.startDate, offer.startTime)}</b>
            </div>
            {facts.map((f, i) => (
                <div key={f.label} className={`cx-tile ${tones[i % tones.length]} cx-c4`}>
                    <span className="cx-label">{f.label}</span>
                    <span className="cx-big">{f.value}</span>
                </div>
            ))}
            {benefits.length > 0 && (
                <div className="cx-tile cx-glass cx-c12">
                    <span className="cx-label">Phúc lợi</span>
                    <div className="cx-row">
                        {benefits.map((b) => <span key={b} className="cx-chip" style={{ background: "#ffffff1f" }}><CheckCircleOutlined />&nbsp;{b}</span>)}
                    </div>
                </div>
            )}
            {offer.candidateVisibleNote && (
                <div className="cx-note cx-c12">
                    <span className="cx-label">Lời nhắn từ nhà tuyển dụng</span>
                    <div style={{ fontWeight: 600 }}>{offer.candidateVisibleNote}</div>
                </div>
            )}
        </div>
    );

    // C23 · Chào mừng gia nhập: lời chào lớn, toàn bộ điều khoản đã nhận, đồ cần mang.
    if (offer.status === "ACCEPTED") {
        const bring = ["CCCD", "Sổ bảo hiểm (nếu có)", "Thông tin tài khoản ngân hàng"];
        return (
            <div className="cx-stack" style={{ maxWidth: 1200, margin: "0 auto", padding: "24px 24px 48px" }}>
                <div style={{ textAlign: "center" }}>
                    <div className="cx-label"><RocketOutlined /> Nhận việc thành công</div>
                    <div className="ats-title">Chào mừng {firstName || "bạn"} đến với {company || "công ty"}!</div>
                    <div className="cx-big">{offer.jobTitle ?? ""}</div>
                </div>
                {terms}
                <div className="cx-tile cx-glass">
                    <span className="cx-label">Mang theo ngày đầu tiên</span>
                    <div className="cx-path">{bring.map((x) => <div key={x} className="cx-node done">{x}</div>)}</div>
                </div>
                <div className="cx-row" style={{ justifyContent: "center" }}>
                    {SHOW_CALENDAR_FILE && <Button size="large" icon={<CalendarOutlined />} onClick={() => downloadIcs({
                        uid: `offer-${offer.id}`, title: `Ngày đầu tiên · ${offer.jobTitle ?? ""}`,
                        start: dayjs(`${offer.startDate}T${(offer.startTime ?? "08:30").slice(0, 5)}`).toISOString(), durationMinutes: 60, location: workplace || null,
                    })}>Thêm vào lịch</Button>}
                    <Button size="large" icon={<DownloadOutlined />} loading={downloading} onClick={downloadPdf}>Tải thư mời PDF</Button>
                    <Button size="large" type="primary" onClick={() => navigate("/my-home")}>Về trang tổng quan</Button>
                </div>
            </div>
        );
    }

    return (
        <div className="cx-stack">
            <div><Button type="link" icon={<LeftOutlined />} style={{ padding: 0 }} onClick={() => navigate("/my-offers")}>Thư mời nhận việc</Button></div>
            <div style={{ textAlign: "center" }}>
                <div className="cx-label">
                    Thư mời nhận việc
                    {pending && daysLeft != null ? ` · ${daysLeft === 0 ? "hết hạn trong hôm nay" : `còn ${daysLeft} ngày`}` : ""}
                </div>
                <div className="ats-title">
                    {offer.status === "DECLINED" ? "Bạn đã từ chối thư mời" : expired ? "Thư mời đã hết hạn" : `Chúc mừng ${firstName || "bạn"}!`}
                </div>
                <div className="cx-big">{offer.jobTitle ?? ""}</div>
            </div>

            {offer.status === "DECLINED" && (
                <InlineNotice tone="neutral">
                    Bạn đã từ chối thư mời này{offer.declineNote ? ` · ${offer.declineNote}` : ""}. Cảm ơn bạn đã phản hồi.
                </InlineNotice>
            )}
            {expired && <InlineNotice tone="warning">Thư mời đã hết hạn phản hồi. Liên hệ bộ phận tuyển dụng nếu bạn vẫn quan tâm.</InlineNotice>}

            {terms}

            <div className="cx-tile cx-hero">
                <div className="cx-between">
                    <Button size="large" icon={<DownloadOutlined />} loading={downloading} onClick={downloadPdf}>Tải thư mời (PDF)</Button>
                    {pending ? (
                        <div className="cx-row">
                            <Button danger size="large" onClick={() => { setDeclineKey(DECLINE_CHOICES[0].key); setNote(""); setDeclineOpen(true); }}>Từ chối</Button>
                            <Button type="primary" size="large" icon={<CheckOutlined />} onClick={() => { setAgree(false); setAcceptOpen(true); }}>Chấp nhận thư mời</Button>
                        </div>
                    ) : (
                        <StatusTag
                            label={offer.status === "DECLINED" ? "Đã từ chối" : expired ? "Đã hết hạn" : "Chưa sẵn sàng"}
                            tone={offer.status === "DECLINED" ? "neutral" : "warning"}
                        />
                    )}
                </div>
            </div>

            <SmallDialog
                open={acceptOpen}
                title={(
                    <span style={{ display: "flex", flexDirection: "column", gap: 12 }}>
                        <span style={{
                            width: 64, height: 64, borderRadius: 18, background: COLORS.successBg, color: COLORS.success,
                            display: "inline-flex", alignItems: "center", justifyContent: "center", fontSize: 28,
                        }}><CheckCircleOutlined /></span>
                        Chấp nhận thư mời?
                    </span>
                )}
                okText="Chấp nhận"
                width={480}
                blockButtons
                okDisabled={!agree}
                okLoading={busy}
                onCancel={() => setAcceptOpen(false)}
                onOk={accept}
            >
                {/* C21: tóm tắt trong ô xám — nhãn trái, giá trị phải. */}
                <div style={{ background: COLORS.fill, borderRadius: 14, padding: "12px 14px", display: "flex", flexDirection: "column", gap: 8, margin: "4px 0 12px" }}>
                    <Summary label="Vị trí" value={offer.jobTitle ?? "—"} />
                    <Summary label="Lương gộp" value={`${formatMoney(offer.salaryOffered)}${pay}`} />
                    <Summary label="Ngày bắt đầu" value={dayjs(offer.startDate).format("DD/MM/YYYY")} />
                </div>
                <Checkbox checked={agree} onChange={(e) => setAgree(e.target.checked)}>
                    Tôi đã đọc và đồng ý với điều khoản trong thư mời
                </Checkbox>
            </SmallDialog>

            <SmallDialog
                open={declineOpen}
                title="Từ chối thư mời"
                okText="Xác nhận từ chối"
                danger
                width={480}
                blockButtons
                okDisabled={!declineKey}
                okLoading={busy}
                onCancel={() => setDeclineOpen(false)}
                onOk={decline}
            >
                <div style={{ display: "flex", flexDirection: "column", gap: 10, marginTop: 4 }}>
                <span style={{ fontSize: 14, fontWeight: 600 }}>Lý do</span>
                <Radio.Group value={declineKey} onChange={(e) => setDeclineKey(e.target.value)}
                    style={{ display: "flex", flexDirection: "column", gap: 12, fontSize: 15 }}
                    options={DECLINE_CHOICES.map((c) => ({ value: c.key, label: c.label }))} />
                <span style={{ fontSize: 13, color: COLORS.textSecondary, marginTop: 6 }}>Ghi chú (không bắt buộc)</span>
                <Input.TextArea rows={3} maxLength={500} value={note} onChange={(e) => setNote(e.target.value)} />
                </div>
            </SmallDialog>
        </div>
    );
}

function Summary({ label, value }: { label: string; value: string }) {
    return (
        <div style={{ display: "flex", justifyContent: "space-between", gap: 12, fontSize: 13 }}>
            <span style={{ color: COLORS.textSecondary }}>{label}</span>
            <b style={{ textAlign: "right" }}>{value}</b>
        </div>
    );
}
