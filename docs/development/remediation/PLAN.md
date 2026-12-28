# Kế hoạch khắc phục TaskPilot

Hai repo `taskpilot` và `taskpilot-frontend` cùng theo kế hoạch này. Đọc [trạng thái bàn giao](STATUS.md) trước khi nhận một hạng mục và [quyết định triển khai](DESIGN.md) trước khi thay đổi hành vi hoặc hợp đồng giữa các module.

## Thứ tự triển khai và tiêu chí hoàn thành

| Phase | Hạng mục | Kiểm chứng |
| --- | --- | --- |
| P0 | Đối chiếu nhánh, schema và giao diện giữa các module. Chuẩn bị PostgreSQL cô lập và tách các ca dùng dịch vụ thật khỏi hồi quy mặc định. | Chạy baseline backend/frontend. Xác minh cấu hình cô lập và ghi mốc commit. |
| P1 | Chuẩn hóa OAuth state, danh tính người dùng, phiên đăng nhập, quyền và hành vi refresh phía frontend. | Kiểm thử HTTP, OAuth, refresh và thu hồi quyền. Kiểm tra khởi tạo và nâng cấp schema. |
| P2 | Vòng đời tài khoản, khôi phục, xác minh email, liên kết OAuth, đặt mật khẩu, mời thành viên và ràng buộc người quản lý dự án. | Kiểm thử tài khoản cũ, luồng thư mời, tranh chấp đồng thời và cập nhật quyền sau thay đổi trạng thái. |
| P3 | Kiểm soát quyền trên API, hành động AI có xác nhận và dữ liệu lấy từ bộ nhớ đệm. | Kiểm tra chéo người dùng và dự án. Kiểm tra xác nhận, hủy, hết hạn và thử lại hành động AI. |
| P4 | Quyền tệp và dọn dẹp, thu hồi quyền STOMP/SSE, thông báo đang chờ, lịch và điều hướng cộng tác. | Kiểm tra tải tệp, thu hồi quyền trong khi kết nối đang mở, retry dọn dẹp và luồng lịch. Xác nhận ACL Drive cũ với chủ sở hữu trong môi trường được phép. |
| P5 | Quy tắc sửa task, chốt sprint, nộp bài, đánh giá độc lập, mở lại task và lịch sử chất lượng. | Kiểm thử lifecycle và thao tác đồng thời trên PostgreSQL. Đối chiếu cùng hành vi trên UI, API và hành động AI. |
| P6 | Tính tải công việc, điểm hiệu suất từ đánh giá hợp lệ và xếp hạng ứng viên từ dữ liệu đúng phạm vi. | Kiểm tra xếp hạng tái lập được, trường hợp thiếu dữ liệu và nguồn của từng tiêu chí. |
| P7 | Kết nối phòng họp, âm thanh, đóng phòng, ghi hình qua trình duyệt, lưu tệp và phát lại. | Hồi quy adapter, upload và playback. Nghiệm thu riêng với phòng LiveKit 4–6 người và tệp Drive được phép dùng để test. |
| P8 | Lưu snapshot gợi ý, liên kết lựa chọn của quản lý với thao tác giao task, dựng dữ liệu từ kết quả duyệt và hiển thị báo cáo. | Trên PostgreSQL thật, chạy gợi ý → chọn người → nộp và duyệt task → xem mẫu đúng phạm vi. Kiểm tra mở lại task, idempotency và tách dữ liệu tổng hợp. |
| P9 | Batch grid search (`grid-search-alpha21-v1`), đánh giá và áp dụng trọng số Adaptive theo phạm vi; ĐÃ merge ([BE #68](https://github.com/taskpilot-platform/taskpilot/pull/68) / [FE #28](https://github.com/taskpilot-platform/taskpilot-frontend/pull/28)). Kiểm kê thực `2026-12-28`: `DATA_INSUFFICIENT` (`0/20` train, `0/5` holdout). | So với trọng số mặc định trên temporal holdout khi đủ mẫu thật. Không seed giả/backdate; preference alignment không đồng nghĩa năng suất thực tế. |
| P10 | P10.1 Analytics (Burndown/Velocity/Workload, `V54`) ĐÃ merge ([BE #69](https://github.com/taskpilot-platform/taskpilot/pull/69) / [FE #29](https://github.com/taskpilot-platform/taskpilot-frontend/pull/29)); còn P10.2 (RAG ≥50 câu có nhãn, mục tiêu PDF ≥80%) và P10.3 (observability/Tempo/load STOMP 10/50/100). | Drift AI đã khóa ở `chore/drift-guards` (`2026-12-28`: 909/909 BE, 34/34 migration, 260/260 FE, 183 Chromium). P10.2/P10.3 theo plan riêng. |
| P11 | Hồi quy cả hai repo, dọn nợ còn lại và chuẩn bị bàn giao bản phát hành. | CI, hợp đồng API, tương thích migration, tài liệu cấu hình, bằng chứng nghiệm thu và kết quả chạy lại kịch bản chính. |

## P9 · Phương án R2 đã triển khai, kiểm chứng local ngày 16/12/2026

1. **P9.1 · Một phiên bản cho mỗi lượt gợi ý.** Runtime và simulator dùng cùng scorer/normalization, scope `(project,manager,BALANCED)`, weights/version/provenance được lưu để truy vết. Thiếu dữ liệu hoặc bằng chứng mất hiệu lực dùng baseline an toàn.
2. **P9.2 · Batch grid search.** R2 chọn bounded search tỷ lệ fit/load, giữ performance prior cố định; tối thiểu20 train và5 temporal holdout. Candidate được chọn trên train, đánh giá trên holdout; no-improvement và reused holdout không được dùng để ép activation. Ghi cutoff/evaluationAsOf, manifest/hash/metrics và giới hạn mẫu. Đây không phải online OGD; cần phản ánh đúng lựa chọn trong báo cáo đề cương.
3. **P9.3 · Approval, activation và rollback.** Approval không đổi runtime. Activation/rollback dùng version/CAS và audit, giữ pointer qua restart; reviewed evidence bị reopen thì invalidation đưa runtime về baseline. Đã kiểm chứng full backend, FE regression và real-HTTP local UAT; vẫn cần review/commit/paired release, không đồng nghĩa đã deploy.

Xem [STATUS](STATUS.md) cho exact source snapshot và logs. Demo có dữ liệu giữ lại cùng hướng dẫn tại `D:/HK6-UIT/DA1/docs/superpowers/handoff/manual-agy/P9-2026-12-15/DEMO.md`.

## P10–P11 · Hạng mục tiếp theo

Đối chiếu source ngày16/12 đã tách bốn kế hoạch thực thi, cùng readiness matrix, tại `D:/HK6-UIT/DA1/docs/superpowers/plans/2026-12-16-*.md`: `p10-analytics`, `p10-rag-evaluation`, `p10-observability-load`, `p11-release-completion`. Các plan có file/interface/test/gate cụ thể; chưa bắt đầu triển khai các feature mới này.

- **Analytics.** Đối chiếu nguồn Burndown/Velocity với thời điểm chốt sprint và thay đổi phạm vi công việc. Dùng lại chức năng sẵn có khi đáp ứng kết quả mong muốn.
- **RAG.** Lifecycle/RBAC/ingestion concurrency đã có code/test, chỉ sửa khi tái hiện lỗi mới. Bổ sung ít nhất50 câu test có nhãn, tách tuning/holdout, corpus/rubric hash và chấm correctness/grounding/abstention; báo kết quả thật so với mục tiêu80%.
- **Quan sát và tải.** Actuator/Prometheus registry, Micrometer/OTLP và dedicated scrape authorization đã có. Kiểm kê metrics thiếu, giữ cardinality thấp; tạo harness10/50/100 STOMP clients và nghiệm thu LiveKit4/6 người, HF playback/Grafana thật. Ghi cấu hình/giới hạn và giữ NOT_RUN cho case chưa chạy.
- **Bàn giao.** Chạy hồi quy backend/frontend, đối chiếu hợp đồng giữa hai repo, kiểm tra Flyway và cập nhật tài liệu cấu hình, giới hạn và kết quả nghiệm thu.

## Kiểm chứng cuối phase

- Backend chạy `mvn verify` với Java 25 và PostgreSQL cô lập theo cấu hình test. Nếu đổi schema, kiểm tra cả khởi tạo DB mới và nâng cấp từ phiên bản trước. Xem [hướng dẫn Flyway](../FLYWAY_TEAM_WORKFLOW.md).
- Frontend chạy `npm test`, `npm run build`, `npx eslint . --max-warnings 0` và `npx playwright test --project=chromium` khi phase thay đổi luồng giao diện; paired Adaptive changes thêm guarded real-backend UAT.
- Chạy lại các luồng đã hoàn tất bị ảnh hưởng. Ghi phạm vi test, kết quả thực tế, commit của hai repo và phần còn chờ kiểm thử bên ngoài trong [trạng thái bàn giao](STATUS.md).
