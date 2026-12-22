package com.matrix.search.document.cleaner;

import org.junit.jupiter.api.Test;

import java.text.Normalizer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class TextNoiseFilterTest {

    @Test
    void normalizesNfdVietnameseAndStripsZeroWidthAndEmojis() {
        String nfd = Normalizer.normalize("Trong kỷ nguyên số tại Đại học Bách khoa Hà Nội", Normalizer.Form.NFD);
        String raw = "🔥\u200D❤\uFE0F  " + nfd + "\u202F“HUST”\u2028chào\u00A0mừng\u200B";

        String cleaned = TextNoiseFilter.normalizeText(raw);

        assertEquals(Normalizer.normalize(cleaned, Normalizer.Form.NFC), cleaned);
        assertTrue(cleaned.contains("Trong kỷ nguyên số tại Đại học Bách khoa Hà Nội"));
        assertFalse(cleaned.contains("🔥"));
        assertFalse(cleaned.contains("\u200D"));
        assertFalse(cleaned.contains("\u200B"));
        assertFalse(cleaned.contains("\u2028"));
        assertFalse(cleaned.contains("\u202F"));
    }

    @Test
    void stripsNukeVietMicrodataSessionTimeoutAndShareWidgets() {
        String raw = "Tài nguyên số 2025-10-29T18:24:44+07:00 2025-10-29T18:24:44+07:00 "
                + "https://hust.edu.vn/vi/tai-nguyen-so/tai-nguyen-so/tai-nguyen-so-1.html "
                + "https://hust.edu.vn/uploads/sys/tai-nguyen-so/2025_10/image-20251029181845-1.png "
                + "Đại học Bách khoa Hà Nội https://hust.edu.vn/uploads/sys/logo-dhbk-1-02_130_191.png "
                + "Thứ ba - 05/12/2023 15:50 "
                + "Trong kỷ nguyên số, nguồn tài nguyên tri thức số đóng vai trò then chốt tại Đại học Bách khoa Hà Nội. "
                + "Tweet Bạn đã không sử dụng Site, Bấm vào đây để duy trì trạng thái đăng nhập. Thời gian chờ: 60 giây "
                + "Giới thiệu bài viết cho bạn bè";

        String cleaned = TextNoiseFilter.stripNoise(raw);

        assertTrue(cleaned.startsWith("Tài nguyên số Trong kỷ nguyên số"));
        assertFalse(cleaned.contains("2025-10-29T18:24:44"));
        assertFalse(cleaned.contains("logo-dhbk"));
        assertFalse(cleaned.contains("Thứ ba - 05/12/2023"));
        assertFalse(cleaned.contains("Tweet"));
        assertFalse(cleaned.contains("duy trì trạng thái đăng nhập"));
        assertFalse(cleaned.contains("Giới thiệu bài viết cho bạn bè"));
    }

    @Test
    void stripsRelatedNewsCommentsAndSiteStatsFooter() {
        String raw = "Thông báo tuyển sinh trình độ thạc sĩ năm 2026 tại Đại học Bách khoa Hà Nội. "
                + "Thí sinh nộp hồ sơ trực tuyến trên cổng tuyển sinh. "
                + "Tweet Ý kiến bạn đọc Bạn cần đăng nhập với tư cách là Thành viên chính thức để có thể bình luận "
                + "Những tin mới hơn Bài viết khác không liên quan (12/07/2026) "
                + "Những tin cũ hơn Tin cũ khác (04/05/2023) "
                + "Bạn đã không sử dụng Site, Bấm vào đây để duy trì trạng thái đăng nhập. Thời gian chờ: 60 giây";

        String cleaned = TextNoiseFilter.stripNoise(raw);

        assertEquals(
                "Thông báo tuyển sinh trình độ thạc sĩ năm 2026 tại Đại học Bách khoa Hà Nội. Thí sinh nộp hồ sơ trực tuyến trên cổng tuyển sinh.",
                cleaned
        );
    }

    @Test
    void stripsHustHighlightStatsFooterAndLibraryChrome() {
        String libraryRaw = "Video hướng dẫn sử dụng thư viện: https://library.hust.edu.vn/node/254 "
                + "Module đếm lượt Tài nguyên số Đại học Bách Khoa Hà Nội "
                + "Hướng dẫn sử dụng trang Tài nguyên số dành cho sinh viên và giảng viên khai thác học liệu nội sinh. "
                + "Ngôn ngữ Tiếng Việt Trung tâm Tri thức số - Đại học Bách khoa Hà Nội "
                + "Số 1 Đại Cồ Việt, phường Bạch Mai, Thành phố Hà Nội "
                + "Điện thoại: (84-24) 3869 2243, Hotline: (84-24) 088 869 2189, Email: tvtqb@hust.edu.vn "
                + "Sitemap Mạng xã hội";

        String cleanedLib = TextNoiseFilter.stripNoise(libraryRaw);
        assertEquals(
                "Hướng dẫn sử dụng trang Tài nguyên số dành cho sinh viên và giảng viên khai thác học liệu nội sinh.",
                cleanedLib
        );

        String statsRaw = "Tổng quan về sứ mạng và tầm nhìn của Đại học Bách khoa Hà Nội trong giai đoạn mới. "
                + "NHỮNG CON SỐ NỔI BẬT THÀNH LẬP NĂM 1956 ĐÀO TẠO >46.000 sinh viên chính quy "
                + ">3.000 học viên cao học và nghiên cứu sinh 177 chương trình đào tạo "
                + "HỢP TÁC > 200 trường Đại học, Trung tâm nghiên cứu khoa học và tổ chức Giáo dục của 32 quốc gia "
                + "500 cán bộ, sinh viên học tập, nghiên cứu, trao đổi quốc tế";

        String cleanedStats = TextNoiseFilter.stripNoise(statsRaw);
        assertEquals("Tổng quan về sứ mạng và tầm nhìn của Đại học Bách khoa Hà Nội trong giai đoạn mới.", cleanedStats);
    }

    @Test
    void stripsInlineCountersSkipLinksAndPreviewBadges() {
        String raw = "Preview Preview Phòng thí nghiệm Trí tuệ nhân tạo ứng dụng cho Robot tại Trường Cơ khí. Đã xem: 249 Phản hồi: 0";
        String cleaned = TextNoiseFilter.stripNoise(raw);
        assertEquals("Phòng thí nghiệm Trí tuệ nhân tạo ứng dụng cho Robot tại Trường Cơ khí.", cleaned);

        String wpRaw = "Skip to content Chương trình đào tạo Khoa học máy tính và Kỹ thuật phần mềm chất lượng cao. Menu Menu Menu © 2026 SEM";
        String cleanedWp = TextNoiseFilter.stripNoise(wpRaw);
        assertEquals("Chương trình đào tạo Khoa học máy tính và Kỹ thuật phần mềm chất lượng cao.", cleanedWp);
    }

    @Test
    void filtersSyntheticNukeVietAndBoilerplateMetaDescriptions() {
        assertEquals("", TextNoiseFilter.cleanDescription(
                "Tài nguyên số - Detail - Tài nguyên số - https://hust.edu.vn/vi/tai-nguyen-so/tai-nguyen-so/tai-nguyen-so-1.html",
                "Tài nguyên số"));
        assertEquals("", TextNoiseFilter.cleanDescription("BK Fintech", "BK Fintech"));
        assertEquals("", TextNoiseFilter.cleanDescription(
                "Trang thông tin này chưa kích hoạt. Vui lòng liên hệ với quản trị viên.",
                ""));
        assertEquals(
                "Trường Điện - Điện tử (SEEE) đào tạo và nghiên cứu hàng đầu Việt Nam.",
                TextNoiseFilter.cleanDescription(
                        "Trường Điện - Điện tử (SEEE) đào tạo và nghiên cứu hàng đầu Việt Nam.",
                        "Trường Điện - Điện tử"
                )
        );
    }

    @Test
    void rejectsPlaceholdersSkeletonsErrorsAndTinyStubsWhileKeepingRealContent() {
        assertFalse(TextNoiseFilter.isSearchable(new CleanedDocumentData("Portal", "", "Loading...")));
        assertFalse(TextNoiseFilter.isSearchable(new CleanedDocumentData("BKOffice", "", "Đang tải ứng dụng...")));
        assertFalse(TextNoiseFilter.isSearchable(new CleanedDocumentData("Account Suspended", "",
                "Account Suspended Please contact your hosting provider.")));
        assertFalse(TextNoiseFilter.isSearchable(new CleanedDocumentData("", "",
                "Trang thông tin này chưa kích hoạt. Vui lòng liên hệ với quản trị viên.")));
        assertFalse(TextNoiseFilter.isSearchable(new CleanedDocumentData("BK Fintech", "",
                "Mini MES Mini MES Content is being updated. Please check back later.")));
        assertFalse(TextNoiseFilter.isSearchable(new CleanedDocumentData("", "",
                "Preview TIN TỨC NỔI BẬT ĐỀ TÀI/DỰ ÁN NGHIÊN CỨU SỞ HỮU TRÍ TUỆ SẢN PHẨM KHOA HỌC CÔNG NGHỆ GIẢI THƯỞNG NỔI BẬT ĐƠN VỊ ĐỒNG HÀNH VÀ LIÊN KẾT")));
        assertFalse(TextNoiseFilter.isSearchable(new CleanedDocumentData("BK Fintech", "",
                "BK Fintech")));
        assertFalse(TextNoiseFilter.isSearchable(new CleanedDocumentData("Stub", "", "ok")));
        assertFalse(TextNoiseFilter.isSearchable(new CleanedDocumentData("Đăng nhập", "",
                "Thành viên đăng nhập Đăng ký Khôi phục mật khẩu")));

        // Legitimate short contact / faculty / announcement pages must be preserved
        assertTrue(TextNoiseFilter.isSearchable(new CleanedDocumentData("Thông báo", "",
                "Thông báo cuộc thi robotics")));
        assertTrue(TextNoiseFilter.isSearchable(new CleanedDocumentData("Liên hệ", "",
                "Hội sinh viên - Đại học Bách khoa Hà Nội Địa chỉ: P208 - C2 - Đại học Bách khoa Hà Nội Email: dtn@hust.edu.vn")));
        assertTrue(TextNoiseFilter.isSearchable(new CleanedDocumentData("BK Fintech", "",
                "Board of Dean Assoc. Prof. Nguyen Binh Minh Dean Assoc. Prof. Nguyen Thi Xuan Hoa Vice-Dean Dr. Do Ba Lam Vice-Dean")));
    }
}
