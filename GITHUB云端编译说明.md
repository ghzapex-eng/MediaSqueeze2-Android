# 用 GitHub 云端生成 APK（无需本地安装 Android Studio）

## 先说明当前 APK 的功能边界
这个仓库包是开发测试版工程。GitHub Actions 只负责编译出 debug APK。
当前工程不会删除或替换原文件；界面中的“压缩后替换原文件”仅为需求占位。
在实现并验证系统删除授权、回滚和荣耀真机行为之前，不能启用自动替换。

## 操作步骤
1. 用电脑浏览器登录 https://github.com/ 并创建一个空仓库（New repository）。
   仓库名建议：MediaSqueeze2-Android。选择 Private（私人）。
2. 进入仓库，选择 Add file → Upload files。
3. 解压本 ZIP，把里面所有文件和 `.github` 隐藏目录中的文件上传到仓库根目录。
   注意：`.github/workflows/android-apk.yml` 必须保留原路径。
4. 点击 Commit changes。
5. 打开仓库顶部的 Actions 标签页，进入 “Android APK” 工作流。
6. 等待运行完成（绿色勾）。
7. 点开最新一次成功运行，在页面底部 Artifacts 下载 `Media-Squeeze-2.0-debug-apk`。
8. 解压下载的 Artifact，得到 `app-debug.apk`，传到荣耀手机安装。
   若手机提示禁止安装未知来源应用，只对本次使用的文件管理器/浏览器授权安装未知应用。

## 如果 Actions 失败
打开失败的 workflow，复制红色报错附近的日志发回给 ChatGPT；不要猜着修改。
## 当前工程测试限制
- 图片输出统一 JPEG；透明 PNG、HEIC、动态照片、EXIF 保留等尚未完整处理。
- 视频质量滑块目前尚未映射到目标码率；视频输出分辨率、字幕/多音轨处理仍待完善。
- 这只是开发测试 APK，不是正式发布版。
- 不要用它批量清理珍贵原件；当前没有自动替换功能。
