# 小滴答 Android App · 在线构建 APK 说明

无需在本机安装 Android 开发环境，用 GitHub 免费自动构建。

## 第一步：准备 GitHub 账号

如果没有，去 https://github.com 注册一个（免费）。

## 第二步：上传项目

1. 打开 https://github.com/new 新建一个仓库，名字随意，比如 `xiaodida`，勾选 **Public**（私有仓库也能构建，但免费额度有限制）。
2. 创建后，把本项目 `android` 文件夹里的**全部内容**上传到这个仓库的根目录。
   - 注意：是 `android` 文件夹**里面**的东西（有 `app/`、`gradle/`、`build.gradle.kts`、`settings.gradle.kts`、`gradlew`、`.github/` 等），**不是**把 `android` 这个文件夹本身传上去。
   - 最简单的方式：在仓库页面点 "uploading an existing file"，把 `android` 里所有文件/文件夹全选拖进去。
3. 确认仓库根目录结构是这样的：
   ```
   .github/workflows/build.yml
   app/
   gradle/wrapper/
   build.gradle.kts
   settings.gradle.kts
   gradle.properties
   gradlew
   gradlew.bat
   ```

## 第三步：自动构建

1. 文件上传后，点仓库顶部的 **Actions** 标签页。
2. 左侧会看到「构建小滴答 APK」，点进去。
3. 如果没自动运行，点右侧 **Run workflow** → **Run workflow** 手动触发。
4. 等待 3～8 分钟（首次会久一点）。
5. 构建完成后，点进这次运行记录，页面底部 **Artifacts** 区域有「小滴答-APK」，点击下载（会是一个 zip）。
6. 解压 zip，得到 `app-release.apk`——这就是可以装到手机的安装包。

## 第四步：安装到手机

1. 把 `app-release.apk` 发到手机（微信文件传输助手、QQ、数据线都行）。
2. 在手机上点开这个 APK，系统提示"未知来源"时选允许（第一次需要）。
3. 安装完成，桌面出现「小滴答」图标。

## 常见问题

- **构建失败**：进 Actions 看红色错误，把报错文字发给我。
- **找不到 Artifacts**：说明构建没成功，看错误日志。
- **手机装不上**：确认手机系统 Android 7.0 以上；检查是否允许了"安装未知应用"。
- **APK 被报毒**：自己构建的应用没有签名证书，部分手机会提示，选择继续安装即可。

## 配对使用

1. 电脑上双击 `desktop/启动电脑端.bat`，屏幕会显示一个 6 位数字和本地网页。
2. 手机打开小滴答 App，点「配对电脑」。
3. 点「自动搜索电脑」会自动填入码，或手动输入电脑屏幕上的 6 位数字，点「连接」。
4. 连上后，两端任务自动双向同步。手机和电脑必须在同一个 WiFi。
