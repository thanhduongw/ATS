import { useCallback, useEffect, useMemo, useState } from "react";
import { useNavigate } from "react-router-dom";
import { App, Button, Modal, Space, Spin, Table, Tag, Tooltip } from "antd";
import { ArrowRightOutlined, ColumnWidthOutlined, EyeOutlined, FileAddOutlined } from "@ant-design/icons";
import type { ColumnsType } from "antd/es/table";
import dayjs from "dayjs";
import type { AxiosError } from "axios";
import { getOffers } from "../offerApi";
import type { ApiMessageResponse, OfferResponse } from "../types";
import { getApplications, advanceApplicationStage } from "../../candidate/applicationApi";
import type { ApplicationResponse } from "../../candidate/types";
import { getEvaluationsByApplications } from "../../interview/interviewApi";
import type { EvaluationResponse, RecommendationType } from "../../interview/types";
import { getPostingById } from "../../recruitment/recruitmentApi";
import { getPipelines } from "../../masterdata/masterdataApi";
import type { PipelineStageResponse } from "../../masterdata/types";
import AiScoreBadge from "../../ai/components/AiScoreBadge";
import { COLORS } from "../../../app/theme";
import { formatMoney } from "../../../app/money";
import EmptyState from "../../../components/ui/EmptyState";
import { useTableScrollY } from "../../../app/useTableScrollY";
import { fixedStageLabel } from "../../../app/stages";

const RECOMMENDATION_LABEL: Record<RecommendationType, string> = {
    STRONG_YES: "Rất khuyến nghị nhận",
    YES: "Khuyến nghị nhận",
    NO: "Không khuyến nghị",
    STRONG_NO: "Kiên quyết không nhận",
};

const RECOMMENDATION_COLOR: Record<RecommendationType, string> = {
    STRONG_YES: "success",
    YES: "success",
    NO: "warning",
    STRONG_NO: "error",
};

/** Quy đổi đề xuất thành điểm để xếp thứ tự gợi ý; HR vẫn tự quyết. */
const RECOMMENDATION_WEIGHT: Record<RecommendationType, number> = { STRONG_YES: 4, YES: 3, NO: 2, STRONG_NO: 1 };
const RECOMMENDATION_ORDER: RecommendationType[] = ["STRONG_YES", "YES", "NO", "STRONG_NO"];

/** Quá 4 cột thì mỗi cột hẹp tới mức không đọc được nhận xét. */
const MAX_COMPARE = 4;

const CONTAINER: React.CSSProperties = {
    display: "flex", flexDirection: "column", flex: 1, height: "calc(100vh - 210px)", minHeight: 360,
};

/** Hồ sơ đã kết thúc thì không còn nằm trong diện cân nhắc. */
const TERMINAL_STAGE_TYPES = ["REJECTED", "HIRED"];
/** Thư mời đã chốt (ứng viên nhận việc). */
const SETTLED_OFFER_STATUSES = ["ACCEPTED"];
/** Thư mời đang giữ suất nhưng chưa có kết quả. */
const PENDING_OFFER_STATUSES = ["DRAFT", "PENDING_APPROVAL", "APPROVED"];
/** Thư mời còn chiếm suất tuyển — khớp với quy tắc chặn headcount ở offer-service. */
const ACTIVE_OFFER_STATUSES = [...PENDING_OFFER_STATUSES, ...SETTLED_OFFER_STATUSES];

interface ComparisonRow {
    application: ApplicationResponse;
    evaluations: EvaluationResponse[];
    /** Phiếu đã nộp và người xem được đọc nội dung. */
    readable: EvaluationResponse[];
    recommendationScore: number | null;
    averageCriteriaScore: number | null;
    salaryProposed: number | null;
    offer: OfferResponse | null;
}

interface Props {
    jobPostingId: number;
    /** Giữ cho tương thích; bảng không còn tiêu đề riêng. */
    showHeader?: boolean;
    /** Hồ sơ người dùng đã chọn ở màn trước (bảng giai đoạn / danh sách ứng viên): xếp lên đầu và tô nền. */
    initialSelectedIds?: number[];
}

/**
 * So sánh mọi hồ sơ đang mở của một việc làm: mỗi ứng viên một dòng (giai đoạn, điểm AI, đề xuất của người
 * phỏng vấn, điểm tiêu chí), bấm dòng để đọc từng phiếu đánh giá, chọn người để gửi thư mời.
 */
export default function CandidateComparisonPanel({ jobPostingId, initialSelectedIds }: Props) {
    const navigate = useNavigate();
    const { message, modal } = App.useApp();

    const [loading, setLoading] = useState(true);
    const [advancing, setAdvancing] = useState(false);
    const [rows, setRows] = useState<ComparisonRow[]>([]);
    const [headcount, setHeadcount] = useState<number | null>(null);
    const [acceptedOfferCount, setAcceptedOfferCount] = useState(0);
    const [pendingOfferCount, setPendingOfferCount] = useState(0);
    const [stages, setStages] = useState<PipelineStageResponse[]>([]);
    const { wrapRef, scrollY } = useTableScrollY([loading, rows.length]);

    const pinnedKey = (initialSelectedIds ?? []).join(",");
    const pinned = useMemo(() => new Set(pinnedKey ? pinnedKey.split(",").map(Number) : []), [pinnedKey]);
    // Hồ sơ chọn sẵn từ màn trước (từ 2 hồ sơ): tích sẵn và mở luôn bảng so sánh.
    const [selectedIds, setSelectedIds] = useState<number[]>(() => (initialSelectedIds ?? []).slice(0, MAX_COMPARE));
    const [compareOpen, setCompareOpen] = useState((initialSelectedIds?.length ?? 0) >= 2);

    const load = useCallback(async () => {
        setLoading(true);
        try {
            const postingRes = await getPostingById(jobPostingId);
            setHeadcount(postingRes.data.headcount ?? null);
            const pipelinesRes = await getPipelines();
            const pipeline = pipelinesRes.data.find((p) => p.id === postingRes.data.pipelineId);
            setStages(pipeline ? [...pipeline.stages].sort((a, b) => a.stageOrder - b.stageOrder) : []);

            const [appsRes, offersRes] = await Promise.all([
                getApplications({ jobPostingId, size: 1000 }),
                getOffers({ jobPostingId, size: 1000 }),
            ]);
            const offers = offersRes.data.content;
            setAcceptedOfferCount(offers.filter((o) => SETTLED_OFFER_STATUSES.includes(o.status)).length);
            setPendingOfferCount(offers.filter((o) => PENDING_OFFER_STATUSES.includes(o.status)).length);

            // Hồ sơ đã kết thúc hoặc đã đóng (rút đơn, xoá dữ liệu, nhận việc nơi khác) không còn để so sánh.
            const open = appsRes.data.content.filter((a) => !TERMINAL_STAGE_TYPES.includes(a.currentStageType) && !a.closedReason);
            if (open.length === 0) {
                setRows([]);
                return;
            }
            const evalRes = await getEvaluationsByApplications(open.map((a) => a.id));
            const evalByApplication = new Map(evalRes.data.map((e) => [e.applicationId, e.evaluations]));
            // Thư mời mới nhất của mỗi hồ sơ — danh sách đã sắp giảm dần theo ngày tạo.
            const offerByApplication = new Map<number, OfferResponse>();
            offers.forEach((o) => { if (!offerByApplication.has(o.applicationId)) offerByApplication.set(o.applicationId, o); });

            setRows(open.map((a) => buildRow(a, evalByApplication.get(a.id) ?? [], offerByApplication.get(a.id) ?? null)));
        } catch (err) {
            const axiosErr = err as AxiosError<ApiMessageResponse>;
            message.error(axiosErr.response?.data?.message ?? "Không tải được dữ liệu so sánh");
        } finally {
            setLoading(false);
        }
    }, [jobPostingId, message]);

    useEffect(() => { load(); }, [load]);

    const sorted = useMemo(
        () => [...rows].sort((a, b) => Number(pinned.has(b.application.id)) - Number(pinned.has(a.application.id)) || compareRows(a, b)),
        [rows, pinned],
    );

    const selectedRows = useMemo(
        () => sorted.filter((r) => selectedIds.includes(r.application.id)),
        [sorted, selectedIds],
    );

    const offerStage = useMemo(() => stages.find((s) => s.stageType === "OFFER"), [stages]);
    const remaining = headcount != null ? headcount - acceptedOfferCount - pendingOfferCount : null;
    const headcountExhausted = remaining != null && remaining <= 0;

    /** Đưa hồ sơ tới vòng Thư mời (lần lượt từng vòng để lịch sử ghi đủ) rồi mở form soạn thư mời. */
    const selectForOffer = (row: ComparisonRow) => {
        if (!offerStage) return;
        const current = row.application.currentStageOrder;
        const steps = offerStage.stageOrder - current;
        if (steps <= 0) {
            navigate(`/offers/create?applicationId=${row.application.id}`);
            return;
        }
        const passing = stages.filter((s) => s.stageOrder > current && s.stageOrder <= offerStage.stageOrder).map((s) => s.name);
        modal.confirm({
            title: `Gửi thư mời cho ${row.application.candidateName}?`,
            content: <>Hồ sơ sẽ chuyển qua: <b>{passing.join(" → ")}</b>. Các ứng viên khác giữ nguyên vòng hiện tại.</>,
            okText: "Tiếp tục",
            cancelText: "Huỷ",
            onOk: async () => {
                setAdvancing(true);
                try {
                    for (let i = 0; i < steps; i += 1) {
                        await advanceApplicationStage(row.application.id, { note: "Được chọn gửi thư mời sau khi so sánh ứng viên" });
                    }
                    navigate(`/offers/create?applicationId=${row.application.id}`);
                } catch (err) {
                    const axiosErr = err as AxiosError<ApiMessageResponse>;
                    message.error(axiosErr.response?.data?.message ?? "Không chuyển được vòng");
                    await load();
                } finally {
                    setAdvancing(false);
                }
            },
        });
    };

    const renderAction = (row: ComparisonRow) => {
        if (row.offer != null && ACTIVE_OFFER_STATUSES.includes(row.offer.status)) {
            return <Button size="small" icon={<EyeOutlined />} onClick={() => navigate(`/offers/${row.offer!.id}`)}>Xem thư mời</Button>;
        }
        const atOfferStage = row.application.currentStageType === "OFFER";
        if (!atOfferStage && row.readable.length === 0) {
            return <span style={{ fontSize: 12, color: COLORS.textMuted }}>Chưa phỏng vấn</span>;
        }
        const blocked = !offerStage ? "Quy trình của việc làm này không có vòng Thư mời"
            : headcountExhausted ? "Việc làm đã dùng hết số lượng tuyển" : null;
        const button = (
            <Button size="small" type="primary" loading={advancing} disabled={!!blocked}
                icon={atOfferStage ? <FileAddOutlined /> : <ArrowRightOutlined />} onClick={() => selectForOffer(row)}>
                Gửi thư mời
            </Button>
        );
        return blocked ? <Tooltip title={blocked}>{button}</Tooltip> : button;
    };

    const columns: ColumnsType<ComparisonRow> = [
        {
            title: "Ứng viên", key: "candidate", ellipsis: true,
            render: (_, row) => (
                <a onClick={(e) => { e.stopPropagation(); navigate(`/candidates/${row.application.candidateId}/applications/${row.application.id}`); }}
                    style={{ fontWeight: 600, color: COLORS.textPrimary }}>
                    {row.application.candidateName}
                </a>
            ),
        },
        { title: "Giai đoạn", key: "stage", width: 120, render: (_, row) => fixedStageLabel(row.application.currentStageType) },
        {
            title: "Điểm AI", key: "ai", width: 150,
            sorter: (a, b) => (a.application.aiScore ?? -1) - (b.application.aiScore ?? -1),
            render: (_, row) => (
                <AiScoreBadge score={row.application.aiScore} tier={row.application.aiTier}
                    status={row.application.aiStatus} injection={!!row.application.aiInjectionDetected} />
            ),
        },
        {
            title: "Đề xuất người phỏng vấn", key: "recommendation", width: 230,
            sorter: (a, b) => (a.recommendationScore ?? -1) - (b.recommendationScore ?? -1),
            render: (_, row) => {
                const recs = row.readable.map((e) => e.overallRecommendation).filter((r): r is RecommendationType => !!r);
                if (recs.length === 0) return <span style={{ color: COLORS.textMuted }}>Chưa đánh giá</span>;
                return (
                    <Space size={4} wrap>
                        {RECOMMENDATION_ORDER.filter((r) => recs.includes(r)).map((r) => {
                            const n = recs.filter((x) => x === r).length;
                            return <Tag key={r} color={RECOMMENDATION_COLOR[r]} style={{ margin: 0 }}>{n > 1 ? `${n}× ` : ""}{RECOMMENDATION_LABEL[r]}</Tag>;
                        })}
                    </Space>
                );
            },
        },
        {
            title: "Điểm TB", key: "score", width: 100,
            sorter: (a, b) => (a.averageCriteriaScore ?? -1) - (b.averageCriteriaScore ?? -1),
            render: (_, row) => row.averageCriteriaScore == null
                ? <span style={{ color: COLORS.textMuted }}>—</span>
                : <b>{row.averageCriteriaScore.toFixed(1)}</b>,
        },
        { title: "", key: "action", width: 140, render: (_, row) => renderAction(row) },
    ];

    if (loading) {
        return <div style={{ ...CONTAINER, alignItems: "center", justifyContent: "center" }}><Spin /></div>;
    }
    const canCompare = selectedRows.length >= 2;

    return (
        <div style={CONTAINER}>
            <div style={{ display: "flex", alignItems: "center", justifyContent: "space-between", gap: 12, marginBottom: 10, flexWrap: "wrap" }}>
                <div style={{ fontSize: 13, color: COLORS.textSecondary }}>
                    {headcount != null && <>Đã tuyển <b>{acceptedOfferCount}/{headcount}</b></>}
                    {pendingOfferCount > 0 && <> · thư mời đang chờ <b>{pendingOfferCount}</b></>}
                    {headcountExhausted && <span style={{ color: COLORS.stageRejected }}> · đã hết suất tuyển</span>}
                </div>
                <Space>
                    {selectedIds.length > 0 && <Button type="text" onClick={() => setSelectedIds([])}>Bỏ chọn</Button>}
                    <Tooltip title={canCompare ? undefined : `Tích chọn 2–${MAX_COMPARE} ứng viên trong bảng`}>
                        <Button type="primary" icon={<ColumnWidthOutlined />} disabled={!canCompare} onClick={() => setCompareOpen(true)}>
                            {canCompare ? `So sánh ${selectedRows.length} ứng viên` : "So sánh"}
                        </Button>
                    </Tooltip>
                </Space>
            </div>

            <Modal
                open={compareOpen && canCompare}
                onCancel={() => setCompareOpen(false)}
                footer={null}
                width={Math.min(220 + selectedRows.length * 260, 1240)}
                title={`So sánh ${selectedRows.length} ứng viên`}
                destroyOnHidden
            >
                <ComparisonColumns rows={selectedRows} renderAction={renderAction} />
            </Modal>
            <div ref={wrapRef} className="table-scroll-wrap">
                <Table
                    rowKey={(row) => row.application.id}
                    size="small"
                    columns={columns}
                    dataSource={sorted}
                    scroll={{ y: scrollY }}
                    pagination={false}
                    rowSelection={{
                        selectedRowKeys: selectedIds,
                        onChange: (keys) => setSelectedIds((keys as number[]).slice(0, MAX_COMPARE)),
                        getCheckboxProps: (row) => ({
                            disabled: selectedIds.length >= MAX_COMPARE && !selectedIds.includes(row.application.id),
                        }),
                    }}
                    onRow={(row) => (pinned.has(row.application.id) ? { style: { background: "var(--ats-brand-faint)" } } : {})}
                    expandable={{
                        expandRowByClick: true,
                        showExpandColumn: false,
                        expandedRowRender: (row) => <EvaluationDetail row={row} />,
                        rowExpandable: (row) => row.evaluations.some((e) => e.submittedAt != null),
                    }}
                    locale={{
                        emptyText: <EmptyState title="Chưa có hồ sơ nào đang mở" description="Việc làm này chưa có ứng viên trong quy trình." />,
                    }}
                />
            </div>
        </div>
    );
}

/**
 * So sánh cạnh nhau: mỗi ứng viên một cột, mỗi tiêu chí một hàng — đọc ngang một hàng là so được cùng một tiêu chí.
 * Ô cao nhất của mỗi tiêu chí (khi có chênh lệch) được tô xanh.
 */
function ComparisonColumns({ rows, renderAction }: { rows: ComparisonRow[]; renderAction: (row: ComparisonRow) => React.ReactNode }) {
    const criteriaNames = Array.from(new Set(rows.flatMap((r) => r.readable.flatMap((e) => e.scores.map((s) => s.criteriaName)))));
    const criteriaAverage = (row: ComparisonRow, name: string) =>
        average(row.readable.flatMap((e) => e.scores).filter((s) => s.criteriaName === name).map((s) => s.score));

    const cell: React.CSSProperties = { padding: "10px 12px", borderBottom: `1px solid ${COLORS.borderLight}`, verticalAlign: "top", fontSize: 13 };
    const label: React.CSSProperties = { ...cell, color: COLORS.textSecondary, fontWeight: 500, width: 180 };
    const bestOf = (values: (number | null)[]) => {
        // Chỉ tô khi có ít nhất 2 người có điểm và điểm khác nhau.
        const present = values.filter((v): v is number => v != null);
        const max = Math.max(...present);
        return (v: number | null) => present.length >= 2 && v === max && present.some((x) => x < max);
    };
    const numberRow = (title: string, values: (number | null)[], format: (v: number) => string) => {
        const isBest = bestOf(values);
        return (
            <tr key={title}>
                <td style={label}>{title}</td>
                {values.map((v, i) => (
                    <td key={rows[i].application.id} style={{ ...cell, fontWeight: isBest(v) ? 700 : 400, color: isBest(v) ? COLORS.success : undefined }}>
                        {v == null ? <span style={{ color: COLORS.textMuted }}>—</span> : format(v)}
                    </td>
                ))}
            </tr>
        );
    };

    return (
        <div style={{ overflowX: "auto" }}>
            <table style={{ width: "100%", borderCollapse: "collapse", tableLayout: "fixed" }}>
                <thead>
                    <tr>
                        <th style={{ ...label, textAlign: "left" }} />
                        {rows.map((r) => (
                            <th key={r.application.id} style={{ ...cell, textAlign: "left" }}>
                                <div style={{ fontWeight: 700, fontSize: 15 }}>{r.application.candidateName}</div>
                                <div style={{ fontSize: 12, color: COLORS.textMuted, fontWeight: 400 }}>{fixedStageLabel(r.application.currentStageType)}</div>
                            </th>
                        ))}
                    </tr>
                </thead>
                <tbody>
                    <tr>
                        <td style={label}>Điểm AI</td>
                        {rows.map((r) => (
                            <td key={r.application.id} style={cell}>
                                <AiScoreBadge score={r.application.aiScore} tier={r.application.aiTier}
                                    status={r.application.aiStatus} injection={!!r.application.aiInjectionDetected} />
                            </td>
                        ))}
                    </tr>
                    <tr>
                        <td style={label}>Đề xuất người phỏng vấn</td>
                        {rows.map((r) => {
                            const recs = r.readable.filter((e) => e.overallRecommendation);
                            return (
                                <td key={r.application.id} style={cell}>
                                    {recs.length === 0 ? <span style={{ color: COLORS.textMuted }}>Chưa đánh giá</span> : (
                                        <Space direction="vertical" size={4}>
                                            {recs.map((e) => (
                                                <span key={e.id}>
                                                    <Tag color={RECOMMENDATION_COLOR[e.overallRecommendation!]} style={{ margin: 0 }}>
                                                        {RECOMMENDATION_LABEL[e.overallRecommendation!]}
                                                    </Tag>
                                                    <span style={{ fontSize: 12, color: COLORS.textMuted }}> · {e.interviewerName}</span>
                                                </span>
                                            ))}
                                        </Space>
                                    )}
                                </td>
                            );
                        })}
                    </tr>
                    {numberRow("Điểm TB tiêu chí", rows.map((r) => r.averageCriteriaScore), (v) => `${v.toFixed(1)} / 5`)}
                    {criteriaNames.map((name) => numberRow(name, rows.map((r) => criteriaAverage(r, name)), (v) => v.toFixed(1)))}
                    <tr>
                        <td style={label}>Lương đề xuất</td>
                        {rows.map((r) => (
                            <td key={r.application.id} style={cell}>
                                {r.salaryProposed == null ? <span style={{ color: COLORS.textMuted }}>—</span> : formatMoney(r.salaryProposed)}
                            </td>
                        ))}
                    </tr>
                    <tr>
                        <td style={label}>Nhận xét</td>
                        {rows.map((r) => (
                            <td key={r.application.id} style={{ ...cell, whiteSpace: "pre-wrap" }}>
                                {r.readable.filter((e) => e.generalComment).map((e) => (
                                    <div key={e.id} style={{ marginBottom: 6 }}>
                                        <div style={{ fontSize: 11, color: COLORS.textMuted }}>{e.interviewerName}</div>
                                        {e.generalComment}
                                    </div>
                                ))}
                                {r.readable.every((e) => !e.generalComment) && <span style={{ color: COLORS.textMuted }}>—</span>}
                            </td>
                        ))}
                    </tr>
                    <tr>
                        <td style={{ ...label, borderBottom: "none" }} />
                        {rows.map((r) => <td key={r.application.id} style={{ ...cell, borderBottom: "none" }}>{renderAction(r)}</td>)}
                    </tr>
                </tbody>
            </table>
        </div>
    );
}

/** Từng phiếu đánh giá đã nộp: người chấm, đề xuất, điểm từng tiêu chí, nhận xét. */
function EvaluationDetail({ row }: { row: ComparisonRow }) {
    const submitted = row.evaluations.filter((e) => e.submittedAt != null);
    return (
        <Space direction="vertical" size={8} style={{ width: "100%" }}>
            {submitted.map((e) => (
                <div key={e.id} style={{ border: `1px solid ${COLORS.borderLight}`, borderRadius: 8, padding: 10, background: "#fff" }}>
                    <Space wrap style={{ marginBottom: 6 }}>
                        <b>{e.interviewerName}</b>
                        {e.overallRecommendation && (
                            <Tag color={RECOMMENDATION_COLOR[e.overallRecommendation]} style={{ margin: 0 }}>
                                {RECOMMENDATION_LABEL[e.overallRecommendation]}
                            </Tag>
                        )}
                        {e.salaryProposed != null && <span style={{ fontSize: 12 }}>Đề xuất lương: <b>{formatMoney(e.salaryProposed)}</b></span>}
                        <span style={{ fontSize: 11, color: COLORS.textMuted }}>{dayjs(e.submittedAt).format("DD/MM/YYYY")}</span>
                    </Space>
                    {!e.contentVisible ? (
                        <div style={{ fontSize: 12, color: COLORS.textMuted }}>Nội dung phiếu này chưa mở cho bạn.</div>
                    ) : (
                        <>
                            {e.scores.length > 0 && (
                                <Space size={4} wrap style={{ marginBottom: 6 }}>
                                    {e.scores.map((s) => (
                                        <Tooltip key={s.criteriaId} title={s.comment || undefined}>
                                            <Tag style={{ margin: 0 }}>{s.criteriaName}: <b>{s.score}</b></Tag>
                                        </Tooltip>
                                    ))}
                                </Space>
                            )}
                            {e.generalComment && <div style={{ fontSize: 12, whiteSpace: "pre-wrap" }}>{e.generalComment}</div>}
                        </>
                    )}
                </div>
            ))}
        </Space>
    );
}

function average(values: number[]) {
    return values.length === 0 ? null : values.reduce((sum, v) => sum + v, 0) / values.length;
}

function buildRow(application: ApplicationResponse, evaluations: EvaluationResponse[], offer: OfferResponse | null): ComparisonRow {
    const readable = evaluations.filter((e) => e.contentVisible && e.submittedAt != null);
    const salaries = readable.map((e) => e.salaryProposed).filter((v): v is number => v != null);
    return {
        application,
        evaluations,
        readable,
        recommendationScore: average(readable.filter((e) => e.overallRecommendation).map((e) => RECOMMENDATION_WEIGHT[e.overallRecommendation!])),
        averageCriteriaScore: average(readable.flatMap((e) => e.scores.map((s) => s.score))),
        salaryProposed: salaries.length > 0 ? Math.max(...salaries) : null,
        offer,
    };
}

/** Thứ tự gợi ý: giai đoạn xa hơn → đề xuất tốt hơn → điểm tiêu chí → điểm AI → nộp sớm hơn. */
function compareRows(a: ComparisonRow, b: ComparisonRow) {
    return (b.application.currentStageOrder - a.application.currentStageOrder)
        || ((b.recommendationScore ?? -1) - (a.recommendationScore ?? -1))
        || ((b.averageCriteriaScore ?? -1) - (a.averageCriteriaScore ?? -1))
        || ((b.application.aiScore ?? -1) - (a.application.aiScore ?? -1))
        || (dayjs(a.application.appliedAt).valueOf() - dayjs(b.application.appliedAt).valueOf());
}
