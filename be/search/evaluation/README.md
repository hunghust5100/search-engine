# Đánh giá xếp hạng Matrix Search

## Kết quả lần đo ban đầu trên 14.414 tài liệu

| Tập | Phiên bản | NDCG@10 | MRR | Precision@10 |
|---|---|---:|---:|---:|
| [12 truy vấn phát triển](results.tsv) | BM25 cũ | 0,6174 | 0,6966 | 0,7417 |
| | Enhanced | 0,8388 | 0,9375 | 0,9167 |
| [6 truy vấn kiểm tra](holdout-results.tsv) | BM25 cũ | 0,5730 | 0,7014 | 0,5833 |
| | Enhanced | 0,8818 | 1,0000 | 0,7667 |

Cả hai phiên bản đọc cùng chỉ mục Lucene. Dữ liệu ban đầu chưa lưu các cạnh liên kết nên kết quả trên chỉ đo phần xếp hạng văn bản. Chưa có bằng chứng về mức tăng hoặc giảm do PageRank trên website HUST.

Với `hoc phi`, kết quả liên quan đầu tiên theo nhãn tăng từ hạng 29 lên hạng 1. Với `IT1`, Precision@10 giảm từ 0,8 xuống 0,7. Các trang cùng nói về khoa học máy tính có thể thuộc chương trình khác. NDCG@10 của `thư viện` và `tuyển sinh đại học 2026` cũng giảm. Xem từng dòng trong hai báo cáo trước khi thay đổi trọng số.

## Chạy lại

Từ `be/search`, dùng Java 25 và một chỉ mục đã được tạo. Mỗi lệnh ghi đè `target/evaluation.tsv`. Các tệp kết quả ở thư mục này là bản ghi của lần đo ban đầu.

```powershell
.\mvnw.cmd '-Dtest=SearchEvaluation' test
Copy-Item .\target\evaluation.tsv .\target\development.tsv
.\mvnw.cmd '-Dtest=SearchEvaluation' '-Dqrels=evaluation/holdout.tsv' test
Copy-Item .\target\evaluation.tsv .\target\holdout.tsv
```

Mặc định công cụ đọc `../data/lucene-index-mongo`. Dùng `-DindexDir` để chọn thư mục Lucene khác. Để đánh giá thêm PageRank, đặt `EVALUATION_MONGODB_URI` hoặc truyền `-DmongoUri` với tên cơ sở dữ liệu tương ứng với chỉ mục. Có thể dùng tài khoản MongoDB có quyền đọc. Khi có cạnh hợp lệ, báo cáo có thêm phiên bản `enhanced+pagerank`. Dòng `PageRank URLs` cho biết số nút dùng để tính điểm, gồm cả những trang không có liên kết đi ra. Khi để trống URI, công cụ chỉ đo xếp hạng văn bản trên chỉ mục.

## Nhãn và chỉ số

- [qrels.tsv](qrels.tsv) có 241 cặp truy vấn và URL. [holdout.tsv](holdout.tsv) có 86 cặp thuộc 6 truy vấn bổ sung chọn sau khi chốt tham số. Hai tập dùng chung kho tài liệu.
- Mỗi dòng UTF-8 gồm truy vấn, điểm liên quan và URL chính xác, cách nhau bằng tab. Điểm 2 cho tài liệu trả lời trực tiếp, 1 cho tài liệu liên quan một phần, 0 cho tài liệu sai mục đích hoặc chỉ nhắc qua từ khóa. Các biến thể có dấu và không dấu cùng ý định trong tập phát triển dùng chung nhãn.
- Trợ lý gán nhãn dựa trên tiêu đề và kiểm tra thêm nội dung SQLite ở một số trường hợp. Tập ứng viên gồm hợp của 10 kết quả đầu mỗi phiên bản, bổ sung một số URL ngoài 10 hạng đầu. Mỗi URL được tính riêng kể cả khi có nội dung trùng. Đây là đánh giá sơ bộ trên mẫu nhỏ, chưa có người đánh giá độc lập hoặc dữ liệu hành vi người dùng.
- NDCG@10 dùng độ lợi `2^grade - 1`, chiết khấu theo `log2(rank + 1)` và chia cho DCG lý tưởng từ nhãn của truy vấn. Nếu không có nhãn dương thì điểm bằng 0.
- RR bằng nghịch đảo vị trí đầu tiên có nhãn 1 hoặc 2 trên toàn bộ danh sách, bằng 0 khi không tìm thấy. MRR là trung bình RR. Precision@10 bằng số URL có nhãn dương trong 10 hạng đầu chia cho 10, kể cả khi có ít hơn 10 kết quả.
- Dòng `MEAN` tính trung bình đều theo truy vấn. Riêng `unjudged@10` ở dòng này là tổng số kết quả chưa có nhãn. URL chưa gán nhãn được tính 0 nên RR có thể bị đánh giá thấp khi kết quả liên quan đầu tiên nằm sâu. Sau khi crawl hoặc đổi mô hình, cần bổ sung nhãn cho các URL mới trước khi kết luận.

## Cách xếp hạng

1. Chế độ cũ dùng MultiFieldQueryParser và BM25 chung với k1 = 1,2 và b = 0,75. Chế độ mới dùng BM25 với (k1, b) lần lượt là (0,9; 0,8) cho tiêu đề, (1,2; 0,5) cho mô tả, (1,5; 0,75) cho nội dung. Các trường bỏ dấu dùng cùng thông số với trường gốc.
2. Với văn bản đơn giản đến 32 tiếng sau phân tích, mỗi tiếng bỏ dấu phân biệt được tính một lần khi xét ngưỡng. Truy vấn 1–2 tiếng yêu cầu khớp đủ, 3 tiếng yêu cầu 2, từ 4 tiếng yêu cầu 75% làm tròn lên. Truy vấn có cú pháp Lucene hoặc nằm ngoài mẫu này dùng bộ phân tích cũ.
3. DisjunctionMax lấy điểm trường tốt nhất và 10% điểm các trường còn lại. Trọng số tiêu đề, mô tả, nội dung là 3, 1,5 và 1. Cụm đúng thứ tự được cộng điểm với hệ số 1,4. Các từ khớp dấu trong trường gốc được cộng điểm. Năm 19xx hoặc 20xx ở cuối truy vấn từ 3 tiếng trở lên là điều kiện bắt buộc và được tăng điểm, đồng thời xét thêm cụm đứng trước năm.
4. Từ điển trong [AdaptiveQuery.java](../src/main/java/com/matrix/search/ranking/AdaptiveQuery.java) mở rộng KTX, CNTT, ĐHBK, HUST, IT1, IT2, AI và scholarship. Chỉ mở rộng AI khi viết hoa. Mỗi cụm thay thế nhận hệ số 0,65 chia cho số tiếng và dùng chung một điều kiện với từ gốc. Dùng ngoặc kép khi muốn tìm nguyên cụm.
5. Crawler lưu liên kết vào trường `outgoingLinks` của `web_documents` trong giao dịch lưu trang. Mỗi lần thu thập thành công một tài liệu, danh sách cạnh đi ra được thay thế. Bỏ qua liên kết tự trỏ, nofollow và một số vùng điều hướng. Mỗi trang lưu tối đa 4 MiB dữ liệu BSON cho mảng liên kết xếp hạng. Giới hạn này chỉ áp dụng cho PageRank. Chỉ cạnh giữa hai URL có trong kho được dùng khi tính điểm.
6. [PageRankService](../src/main/java/com/matrix/search/ranking/PageRankService.java) cập nhật nền khi ứng dụng sẵn sàng và sau khi ghi trạng thái cuối của lượt thu thập. Hệ số damping bằng 0,85. Trọng số từ các trang không có liên kết đi ra được chia đều. Dừng khi tổng thay đổi tuyệt đối dưới 1e-9 hoặc sau 100 vòng.
7. [SearchRanking](../src/main/java/com/matrix/search/ranking/SearchRanking.java) áp dụng bộ lọc tên miền trước khi xếp lại 100 kết quả đầu, rồi mới phân trang. Với r bằng PageRank nhân tổng số trang, điểm văn bản được nhân với `1 + 0.15 × r / (1 + r)`. Mức tăng tối đa dưới 15%. Khi chưa có đồ thị, giữ nguyên điểm văn bản. Các tài liệu cũ cần được thu thập lại để có dữ liệu liên kết.
