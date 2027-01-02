# Ép RAM

App Android ép RAM tới khi văng: cấp phát và ghi đầy bộ nhớ thật nhanh, buộc hệ thống dọn app nền, cho tới khi chính app bị tắt. Giống các app kiểu Fill RAM Memory nhưng ép bằng code native nhiều luồng nên nhanh hơn nhiều.

Dự án cá nhân, cài bằng APK, không có quyền Internet.

Chạy trên Android 5.0 trở lên, cả máy 64-bit lẫn 32-bit (một file APK chung cho arm64, arm 32-bit, x86_64, x86).

## Tính năng

- Ép bằng code C chạy song song trên mọi nhân CPU, mỗi luồng xin từng khối 16 MB và ghi kín từng trang.
- Ba chế độ tốc độ:
  - **Tự điều tốc** (mặc định): ép hết ga khi RAM còn trống nhiều, tự giảm tốc khi RAM sắp cạn để máy kịp tắt app nền và đẩy dữ liệu sang swap.
  - **Hết ga**: không giới hạn, văng nhanh nhất, máy có thể đơ ở đoạn cuối.
  - **Tự chọn**: giữ một tốc độ cố định từ 16 tới 4096 MB/s.
- Hai kiểu dữ liệu:
  - **Ngẫu nhiên** (mặc định): không nén được, chiếm RAM thật.
  - **Chạm trang**: mỗi trang chỉ ghi vài byte, nén được gần hết nên con số ép được rất lớn.
- Nút ép thêm từng mức (+100 MB, +500 MB, +1 GB), dừng giữa chừng, giải phóng hết.
- Hiển thị trực tiếp: đã ép bao nhiêu, tốc độ, RAM trống, swap đã dùng, phần của app đã bị đẩy sang swap.
- Ghi lại kết quả mỗi lần ép, kể cả khi app bị văng: mức ép được, thời gian, chế độ, lý do bị tắt (Android 11 trở lên).
- Nút **Sao chép nhật ký**: chép thông tin máy, các lần ép gần đây và diễn biến của lần ép cuối để dán đi nơi khác.
- Foreground service giữ app ở mức ưu tiên cao để hệ thống tắt app nền trước.

## Cài đặt

Tải `ep-ram.apk` ở tab **Releases** rồi mở file để cài. Mỗi lần push lên nhánh `main`, GitHub Actions tự build và tạo một Release mới. Các bản đều ký bằng cùng một khóa nên cài đè lên bản cũ được.

Trên MIUI/HyperOS nên vào thông tin ứng dụng, phần tiết kiệm pin, chọn "Không hạn chế" để app không bị tắt sớm.

## Lưu ý khi dùng

- App nền sẽ bị tắt khi RAM cạn. Lưu việc dang dở ở app khác trước khi ép.
- Cuối quá trình máy có thể đơ vài giây. Nếu đơ hẳn, giữ nút nguồn khoảng 10 giây để khởi động lại, hoặc chạy `adb shell am force-stop com.baophan.epram` rồi `adb reboot` từ máy tính nếu đã bật gỡ lỗi USB.
- Trên máy 32-bit, một app chỉ có 3 đến 4 GB vùng địa chỉ và Android đã dùng trước một phần, nên mức ép tối đa thấp hơn thế (trên máy ảo Android 5.0 x86 là khoảng 1,5 GB). Nếu chạm mức đó trước khi bị hệ thống tắt, app tự dừng ép, vẫn giữ phần đã ép và báo trên màn hình. Dễ gặp ở máy 32-bit có nhiều RAM hoặc khi dùng chế độ "Chạm trang".
- Nếu máy bật RAM ảo (mở rộng bộ nhớ), ép đầy sẽ ghi xuống bộ nhớ trong khá nhiều. Thỉnh thoảng thử thì không sao, không nên ép liên tục hằng ngày.

## Cấu trúc mã nguồn

| Đường dẫn | Nội dung |
| --- | --- |
| `app/src/main/cpp/ramfill.c` | Lõi ép RAM: luồng ghi, điều tốc, file tiến độ |
| `app/src/main/cpp/ramfill_jni.c` | Cầu nối JNI |
| `app/src/main/java/com/baophan/epram/FillEngine.kt` | Trạng thái, cài đặt, lịch sử |
| `app/src/main/java/com/baophan/epram/FillService.kt` | Foreground service |
| `app/src/main/java/com/baophan/epram/ui/MainScreen.kt` | Giao diện Compose |
| `app/src/androidTest/` | Test giao diện chạy trên máy ảo |
| `tools/native_test/` | Test lõi C trên Linux (kèm sanitizer) |
| `tools/ci/emulator_test.sh` | Kịch bản test trên máy ảo của CI |

Chế độ tự điều tốc dựa vào `MemAvailable` trong `/proc/meminfo`. Các ngưỡng nằm ở đầu file `ramfill.c` (`RF_AUTO_*`): trên 12% RAM (tối thiểu 1 GB) thì không giới hạn, từ đó giảm dần xuống 96 MB/s khi còn 4% (tối thiểu 300 MB).

## Build

- **GitHub Actions**: workflow `.github/workflows/build.yml` build bản release, chạy test lõi C, và chạy app trên máy ảo Android 5.0, 10, 11 (bản ARM 32-bit), 13 và 14.
- **Android Studio**: mở thư mục dự án, cần NDK 26.1.10909125 và CMake 3.22.1.
- **Dòng lệnh**: JDK 17, Gradle 8.9, rồi `gradle assembleRelease`.

Test lõi C trên Linux:

```bash
bash tools/native_test/run.sh
```

`app/epram.keystore` là khóa ký cố định dùng cho bản cài tay, mật khẩu ghi sẵn trong `app/build.gradle.kts`. Khóa này không bảo vệ gì ngoài việc cho phép cài đè giữa các bản build.
