import { useLayoutEffect, type ReactNode } from "react";
import "../features/candidate/candidate.css";

/** Bọc các khung ứng viên / trang tuyển dụng: gắn lớp "cx" để candidate.css chỉ áp cho khu này. */
export default function CandidateSkin({ children }: { children: ReactNode }) {
    useLayoutEffect(() => {
        document.body.classList.add("cx");
        return () => document.body.classList.remove("cx");
    }, []);
    return <>{children}</>;
}
