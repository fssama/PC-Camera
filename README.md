# 电脑摄像头

Windows 端通过局域网 TLS 会话接收实时画面，电脑端快门向 Android 端请求一张静态照片。发布包附带 Windows 11 Media Foundation 虚拟摄像头组件，可为支持的软件提供视频输入。

1.2.0 将实时预览目标提高到 30 fps。两端均可选择 Camera2 开放的镜头。连接时在手机输入电脑地址，并在 Windows 端允许请求。首次连接后手机会记住电脑证书。两端需要使用相同版本的连接协议。

- `Windows` 是 C# WPF 桌面程序。连接控制和拍照处理在 Windows 进程内运行。
- `Android` 是使用 Camera2 的 Android 应用。应用显示共享状态，并在界面进入后台时关闭相机和连接。
- `VirtualCamera` 是编译为 x64 COM DLL 的 Media Foundation 源。它通过本机命名管道读取桌面程序提供的画面，断流后输出黑帧。
- `Setup-SystemCamera.ps1` 管理虚拟摄像头 COM 注册和对应的专用网络防火墙规则。

## 构建

Windows 1.1.0 增加本地 JPEG 和 PNG 照片处理。只写入设备信息时复用原图压缩数据，并在 EXIF 的 HostComputer 中记录当前电脑。预览支持按显示方向框选或按像素裁边。导出规则见「使用说明.txt」。

Windows 应用需要 .NET SDK 和 .NET 8 Windows Desktop 目标包。

```powershell
dotnet publish .\Windows -c Release -r win-x64 --self-contained true -p:PublishSingleFile=true -p:IncludeNativeLibrariesForSelfExtract=true -p:EnableCompressionInSingleFile=true -p:DebugType=None -o .\dist\Windows
```

虚拟摄像头需要 x64 MSVC、Windows SDK 10.0.28000 的标头和 x64 链接库，以及 Windows Implementation Library 的 `include` 目录。分别传给 `VirtualCamera\Build-WindowsNative.ps1` 的 `-Compiler`、`-SdkHeaders`、`-SdkLibPackage` 和 `-WilHeaders`。通过 `-Output .\dist\Windows\PcCameraSource.dll` 将 DLL 放在 EXE 同一目录，再复制根目录中的安装和移除脚本。

Android 构建需要 JDK、Android API 35 的 `android.jar` 和 Build Tools 35.0.0。将签名密码放到当前终端的 `PC_CAMERA_SIGNING_PASSWORD` 环境变量，再运行：

```powershell
.\Android\Build-Android.ps1 -PlatformJar <android.jar路径> -BuildTools <BuildTools目录> -Output .\dist\PC-Camera-Android.apk -Keystore .\keys\pc-camera.p12
```

工具会创建或复用指定的签名密钥。发布 APK 由本地测试发布密钥签名。替换签名密钥后，安装时需要按 Android 的签名规则处理旧版本。

## 第三方组件

虚拟摄像头的 COM 媒体源基于 Simon Mourier 的 VCamSample，使用 MIT 许可。原许可见 `VirtualCamera\LICENSE-VCamSample.txt`。Windows 发布包附带 .NET 及 WIL 许可声明。
