# CloudStream Subtitle Suite Enricher 🚀

Một extension duy nhất cho [CloudStream](https://github.com/recloudstream/cloudstream): tự động trích xuất và nhúng phụ đề tiếng Việt (Anime47), tiếng Nhật (Kitsunekko), đa ngôn ngữ (Stremio: Kitsu, Cinemeta, OpenSubtitles v3, SubSense, Custom Addons) và dịch phụ đề tự động bằng AI (Gemini, OpenAI, Claude).

> **Quan trọng khi nâng cấp từ bản cũ:** hãy gỡ cài đặt 4 extension cũ (`AiSubtitleTranslator`, `Anime47SubtitleEnricher`, `KitsunekkoSubtitleEnricher`, `StremioSubtitleEnricher`) trước khi cài `Subtitle Suite Enricher`. Cài chung 4 extension cũ có thể gây xung đột wrapper và làm phụ đề chập chờn.

---

## 📲 Cài đặt nhanh vào CloudStream

1. Mở **CloudStream** → **Cài đặt (Settings)** → **Tiện ích mở rộng (Extensions)**.
2. Nhấn **Thêm kho lưu trữ (Add Repository)**.
3. Dán URL:
```text
https://raw.githubusercontent.com/Tinnguyen8426/cloudstream-extensions/builds/repo.json
```
4. Lưu và cài đặt **Subtitle Suite Enricher** (`SubtitleSuiteEnricher.cs3`).

---

## 🧩 Tính năng (một extension duy nhất)

- **Anime47:** phụ đề tiếng Việt (softsub ASS/SRT) từ Anime47, hỗ trợ tài khoản VIP.
- **Kitsunekko:** phụ đề tiếng Nhật, giải nén `.zip` trực tiếp (chống ZipSlip), nhận diện Shift-JIS/UTF-8.
- **Stremio:** phụ đề đa ngôn ngữ từ Kitsu, Cinemeta, OpenSubtitles v3, SubSense và custom addons.
- **AI Subtitle Translator:** dịch phụ đề tự động (Gemini/OpenAI/Claude), track tạm thời + track hoàn chỉnh, chế độ dịch thủ công, xuất SRT, cache bền.
- **Cài đặt hợp nhất:** một dialog hub gồm 4 mục cài đặt cho AI, Anime47, Kitsunekko, Stremio.

---

## ⚡ Kiến trúc

```text
ExoPlayer / Trình phát
     │
     ▼
[SubtitleEnrichedMainAPI]  (một wrapper duy nhất, reconcile idempotent mỗi 3s)
     ├─► Anime47  (phụ đề Việt)
     ├─► Kitsunekko (phụ đề Nhật)
     ├─► Stremio (phụ đề đa ngôn ngữ)
     └─► AISubtitleInterceptor (dịch AI: track tạm thời 0ms, track hoàn chỉnh sau)
     │
     ▼
[Base Provider (Torrentio, AnimePahe...)] → trả link video ngay lập tức
```

- 3 nguồn phụ đề chạy song song, dùng chung ngân sách **4.5 giây**.
- Link video được chuyển ngay cho trình phát (0ms passthrough), không chờ cào phụ đề.
- Loại trùng URL phụ đề trước khi phát.
- Hook idempotent: không bọc nhiều lớp, không nhân đôi source trong danh sách nhà cung cấp; tự bỏ wrapper của extension cũ nếu còn sót.

---

## 🛠️ Biên dịch từ mã nguồn

Yêu cầu: Python 3.8+, Java JDK 17+.

```bash
# Biên dịch và đóng gói extension duy nhất
python SubtitleSuiteEnricher/build_plugin.py

# Tạo metadata repo (plugins.json, repo.json, dist/)
python make_repo.py
```
