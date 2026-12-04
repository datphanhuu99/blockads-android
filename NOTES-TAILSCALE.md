# Ghi chú tiếp tục: BlockAds + Tailscale trên Android

## Trạng thái

Người dùng yêu cầu clone và ghi chú để làm sau khi có thời gian.
Chưa triển khai tích hợp Tailscale, chưa cài dependencies, chưa build hoặc thử APK.
Không coi các hướng kỹ thuật dưới đây là thiết kế đã chốt hay tính năng đã hoạt động.

- Upstream: https://github.com/pass-with-high-score/blockads-android
- Commit khi clone: 1338f8b04ba44354b7b20b69c63b2709313b3142
- Clone nông: git clone --depth=1 (không tải toàn bộ lịch sử binary cũ).
- Thư mục: /mnt/workspace/datphan/project/extension/blockads-android

## Mục tiêu người dùng

Một app Android chặn quảng cáo local nhưng vẫn truy cập được mạng Tailscale.
Ưu tiên tận dụng nền tảng BlockAds, không chuyển extension AdGuard thành APK.
Muốn giữ khả năng quản lý list và rule tùy chỉnh ngay trên điện thoại.

## Ý tưởng đang xem xét

Dùng chung một Android VpnService cho lọc quảng cáo và engine Tailscale nhúng.
Không mở đồng thời VPN local của BlockAds và VPN của app Tailscale chính thức.
Dự kiến phân luồng:
- DNS: lọc local, phối hợp MagicDNS và DNS tailnet.
- Đích tailnet/subnet được cho phép: qua Tailscale.
- Internet: trực tiếp; exit node là phần mở rộng cần thiết kế riêng.

Bản đầu có thể tập trung DNS local + truy cập tailnet. Tương tác với lọc HTTPS,
exit node và các outbound khác cần khảo sát trước khi quyết định phạm vi.

## Những gì đã xem trong mã nguồn

- Kotlin/Compose quản lý UI và service; tunnel/ là module Go, đưa sang Android qua gomobile.
- tunnel/outbound.go có OutboundAdapter và Router, là điểm khảo sát tích hợp.
- Quan trọng: nhánh SupportsStreams trong Router.RoutePacket còn ghi chưa triển khai.
  Không thể kết luận chỉ thêm một adapter L4/tsnet là đủ chạy.
- tunnel/fulltunnel.go có luồng TUN/gVisor riêng; phải xác định đường dữ liệu thật
  của từng chế độ trước khi nối Tailscale.
- Hỗ trợ WireGuard profile không đồng nghĩa hỗ trợ Tailscale.
- Đọc docs/TUNNEL.md để hiểu tunnel.aar và cách build từ source.

Đây là khảo sát ban đầu, chưa audit đầy đủ và chưa kiểm chứng trên Android.

## Các việc cần làm khi quay lại

1. Đọc AGENTS.md, GEMINI.md và .agents/rules/ trước khi sửa.
2. Kiểm tra lại HEAD/upstream và yêu cầu toolchain thực tế trong Gradle, tunnel/go.mod,
   scripts/build_tunnel.sh; tài liệu và code có thể khác phiên bản.
3. Build baseline và chạy trên thiết bị/emulator trước khi đổi lõi mạng.
4. So sánh engine Tailscale Android với tsnet/userspace; thử nghiệm nhỏ trước khi
   chọn cách tích hợp. tsnet tự nó không cung cấp VPN toàn thiết bị.
5. Thiết kế quyền sở hữu TUN, TCP/UDP, IPv4/IPv6, route tailnet/subnet, đường trả gói,
   socket protection để tránh vòng lặp VPN và cơ chế DNS/MagicDNS.
6. Bổ sung đăng nhập/đăng xuất Tailscale, lưu khóa an toàn, trạng thái kết nối;
   không lưu auth key hay token vào repo hoặc ghi chú.
7. Kiểm tra đổi Wi-Fi/4G, sleep/reconnect, ACL, truy cập NAS/server, DNS bị chặn,
   DNS tailnet, và Internet khi Tailscale mất kết nối.
8. Sau baseline DNS + tailnet ổn định mới đánh giá exit node và lọc HTTPS.

## Tham khảo

- https://tailscale.com/docs/features/tsnet
- https://github.com/tailscale/tailscale-android
- https://tailscale.com/docs/reference/faq/other-vpns
- https://tailscale.com/docs/reference/dns-in-tailscale

Khi tiếp tục có thể nói: "Tiếp tục dự án blockads-android theo NOTES-TAILSCALE.md".
