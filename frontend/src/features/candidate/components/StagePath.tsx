import { CheckOutlined } from "@ant-design/icons";
import { FIXED_STAGES, type FixedStage } from "../../../app/theme";
import { FIXED_STAGE_LABEL, toFixedStage } from "../../../app/stages";
import type { CandidateApplicationResponse } from "../types";

const STEPS: FixedStage[] = FIXED_STAGES.filter((s) => s !== "REJECTED");

/** Các chặng tuyển dụng của một đơn: đã qua (xanh), đang ở (cam, nhấp nháy), chưa tới (mờ). */
export default function StagePath({ app }: { app: CandidateApplicationResponse }) {
    const stage = toFixedStage(app.currentStageType);
    // Đơn đã đóng: không biết dừng ở vòng nào → chỉ đánh dấu bước "Ứng tuyển".
    const rank = stage === "REJECTED" ? 0 : STEPS.indexOf(stage);
    return (
        <div className="cx-path">
            {STEPS.map((s, i) => {
                const done = stage === "HIRED" || i < rank || (stage === "REJECTED" && i === 0);
                const current = !done && stage !== "REJECTED" && i === rank;
                return (
                    <div key={s} className={`cx-node${done ? " done" : current ? " now" : ""}`}>
                        {FIXED_STAGE_LABEL[s]}
                        <small>{done ? <><CheckOutlined /> Đã qua</> : current ? "Đang ở đây" : "Sắp tới"}</small>
                    </div>
                );
            })}
        </div>
    );
}
