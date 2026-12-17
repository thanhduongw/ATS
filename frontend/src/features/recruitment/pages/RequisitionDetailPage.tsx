import { useCallback, useEffect, useState } from "react";
import { Button, Spin } from "antd";
import { useNavigate, useParams } from "react-router-dom";
import { getRequisitionById } from "../recruitmentApi";
import type { JobRequisitionResponse } from "../types";
import RequisitionReviewView from "../components/RequisitionReviewView";
import RequisitionHmView from "../components/RequisitionHmView";
import { useAppSelector } from "../../../app/hooks";
import { useRecruitmentCatalogs } from "../useRecruitmentCatalogs";
import { InlineNotice } from "../../../components/ui/designKit";

/**
 * R03 / H06 / H07 · Chi tiết yêu cầu tuyển dụng — trang riêng (DS06: không dùng ngăn kéo/modal
 * cho nội dung dài). Chuyên viên tuyển dụng / Quản trị: RequisitionReviewView (R03–R05); Đại diện phòng ban: RequisitionHmView
 * (Quản trị cũng dùng RequisitionHmView khi yêu cầu đang là bản nháp / cần sửa).
 */
export default function RequisitionDetailPage() {
    const { id } = useParams();
    const navigate = useNavigate();
    const cat = useRecruitmentCatalogs();
    const role = useAppSelector((s) => s.auth.user?.role);
    const isHm = role === "HIRING_MANAGER";
    const [item, setItem] = useState<JobRequisitionResponse | null>(null);
    const [loading, setLoading] = useState(true);
    const [failed, setFailed] = useState(false);

    const load = useCallback(async () => {
        try {
            const r = await getRequisitionById(Number(id));
            setItem(r.data);
            setFailed(false);
        } catch {
            setFailed(true);
        } finally {
            setLoading(false);
        }
    }, [id]);

    useEffect(() => { void load(); }, [load]);

    if (loading) return <div style={{ padding: 60, textAlign: "center" }}><Spin /></div>;
    if (failed || !item) {
        return (
            <InlineNotice tone="danger" action={<Button onClick={() => navigate("/recruitment/requisitions")}>Về danh sách</Button>}>
                Không tải được yêu cầu tuyển dụng này.
            </InlineNotice>
        );
    }

    // Quản trị (toàn quyền): bản nháp / cần sửa thì dùng màn của người tạo (sửa, gửi duyệt, xoá nháp);
    // các trạng thái còn lại dùng màn duyệt của HR.
    const adminEditable = role === "COMPANY_ADMIN" && (item.status === "DRAFT" || item.status === "CHANGES_REQUESTED");
    if (isHm || adminEditable) return <RequisitionHmView requisition={item} cat={cat} />;

    return <RequisitionReviewView requisition={item} cat={cat} onChanged={() => void load()} />;
}
