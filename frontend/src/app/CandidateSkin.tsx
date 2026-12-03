import { useLayoutEffect, type ReactNode } from "react";
import { ConfigProvider, theme, type ThemeConfig } from "antd";
import "../features/candidate/candidate.css";

/** Ant Design bản tối cho khu ứng viên — khớp bảng màu trong candidate.css. */
const DARK: ThemeConfig = {
    // Không kế thừa màu thành phần của bộ sáng (nền ô nhập, nút phụ…).
    inherit: false,
    algorithm: theme.darkAlgorithm,
    token: {
        colorPrimary: "#c8ff5a", colorLink: "#5fe3cc", colorLinkHover: "#8ff0de", colorInfo: "#5fe3cc",
        colorBgBase: "#07211e", colorBgContainer: "#0f2f2b", colorBgElevated: "#12362f", colorTextBase: "#effaf7",
        colorTextLightSolid: "#07211e", borderRadius: 14, borderRadiusLG: 24,
        fontFamily: "'Be Vietnam Pro', system-ui, -apple-system, 'Segoe UI', sans-serif",
    },
    components: {
        Button: { borderRadius: 20, borderRadiusLG: 24, controlHeight: 36, controlHeightLG: 46, primaryShadow: "none", defaultShadow: "none", primaryColor: "#07211e", dangerColor: "#ffffff" },
        Input: { borderRadius: 18, controlHeight: 40, controlHeightLG: 48 },
        Select: { borderRadius: 18, controlHeight: 40 },
        DatePicker: { borderRadius: 18, controlHeight: 40 },
    },
};

/** Bọc các khung ứng viên / trang tuyển dụng: đổi màu nền toàn trang (kể cả hộp thoại, menu thả). */
export default function CandidateSkin({ children }: { children: ReactNode }) {
    useLayoutEffect(() => {
        document.body.classList.add("cx");
        return () => document.body.classList.remove("cx");
    }, []);
    return <ConfigProvider theme={DARK}>{children}</ConfigProvider>;
}
