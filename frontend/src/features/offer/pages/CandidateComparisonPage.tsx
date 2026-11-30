import { useEffect, useMemo, useState } from "react";
import { useSearchParams } from "react-router-dom";
import { App, Card, Select } from "antd";
import type { AxiosError } from "axios";
import CandidateComparisonPanel from "../components/CandidateComparisonPanel";
import type { ApiMessageResponse } from "../types";
import { getPostings } from "../../recruitment/recruitmentApi";
import type { JobPostingResponse } from "../../recruitment/types";
import EmptyState from "../../../components/ui/EmptyState";
import { PageBreadcrumb } from "../../../components/ui/PageHeader";
import { listCardStyle, listCardBodyStyle } from "../../../components/ui/listStyles";
import { filterOptionByLabel } from "../../../app/text";

/** Việc làm còn tuyển. Việc làm đã đóng vẫn mở được nếu đi thẳng tới bằng ?postingId=. */
const COMPARABLE_STATUSES = ["OPEN", "PAUSED"];

/**
 * So sánh ứng viên của một việc làm. ?postingId= chọn sẵn việc làm; ?ids=1,2 là hồ sơ đã chọn ở màn trước
 * (danh sách ứng viên / bảng giai đoạn) — được xếp lên đầu bảng.
 */
export default function CandidateComparisonPage() {
    const { message } = App.useApp();
    const [searchParams, setSearchParams] = useSearchParams();
    const selectedId = searchParams.get("postingId") ? Number(searchParams.get("postingId")) : null;
    const pinnedIds = useMemo(
        () => (searchParams.get("ids") ?? "").split(",").map(Number).filter((n) => Number.isFinite(n) && n > 0),
        [searchParams],
    );

    const [postings, setPostings] = useState<JobPostingResponse[]>([]);
    const [loading, setLoading] = useState(true);

    useEffect(() => {
        getPostings({ size: 1000 })
            .then((r) => {
                setPostings(r.data.content);
                // Chưa chọn việc làm: mở sẵn việc làm đang tuyển đầu tiên.
                if (!searchParams.get("postingId")) {
                    const first = r.data.content.find((p) => p.status === "OPEN");
                    if (first) setSearchParams({ postingId: String(first.id) }, { replace: true });
                }
            })
            .catch((err) => {
                const axiosErr = err as AxiosError<ApiMessageResponse>;
                message.error(axiosErr.response?.data?.message ?? "Không tải được danh sách việc làm");
            })
            .finally(() => setLoading(false));
    // eslint-disable-next-line react-hooks/exhaustive-deps -- chỉ chọn sẵn một lần khi mở trang
    }, [message]);

    const options = useMemo(
        () => postings
            .filter((p) => COMPARABLE_STATUSES.includes(p.status) || p.id === selectedId)
            .map((p) => ({ value: p.id, label: p.departmentName ? `${p.title} — ${p.departmentName}` : p.title })),
        [postings, selectedId],
    );

    return (
        <div className="page-shell animate-fade-in">
            <PageBreadcrumb className="page-shell-fixed" />
            <Card className="table-card-fill" style={listCardStyle} styles={{ body: listCardBodyStyle }}>
                <div style={{ display: "flex", alignItems: "center", gap: 12, marginBottom: 12, flexShrink: 0 }}>
                    <span style={{ fontWeight: 600, fontSize: 15 }}>So sánh ứng viên</span>
                    <Select
                        style={{ minWidth: 380 }}
                        popupMatchSelectWidth={false}
                        placeholder="Chọn việc làm"
                        showSearch
                        optionFilterProp="label" filterOption={filterOptionByLabel}
                        loading={loading}
                        value={loading ? undefined : selectedId ?? undefined}
                        onChange={(v) => setSearchParams({ postingId: String(v) })}
                        notFoundContent="Chưa có việc làm nào đang tuyển"
                        options={options}
                    />
                </div>
                {selectedId ? (
                    <CandidateComparisonPanel key={selectedId} jobPostingId={selectedId} initialSelectedIds={pinnedIds} />
                ) : (
                    <EmptyState title="Chọn việc làm" description="Ứng viên được so sánh trong cùng một việc làm." />
                )}
            </Card>
        </div>
    );
}
