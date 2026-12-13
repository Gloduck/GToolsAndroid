# GToolsAndroid

[English](README.md) | 简体中文

GToolsAndroid 是 [GTools 代码编辑器](https://github.com/Gloduck/GTools/blob/master/README.zh-CN.md#代码编辑器) 的 Android 客户端，可以连接自己部署的编辑器，直接在手机上编辑项目。

## 功能

- 本地文件夹和浏览器文件夹（OPFS）
- 横竖屏切换和外接键盘快捷键
- HTML 和 Markdown 预览截图共享
- 本地执行器，支持普通和 Root 模式
- 网络请求和控制台调试
- AI 和执行器任务后台运行支持

## 应用预览

<img src="docs/images/editor.png" alt="横屏下的编辑器和 AI 助手" width="860">

| 选择工作目录 | 网络请求 | 控制台 |
| --- | --- | --- |
| <img src="docs/images/directory.png" alt="本地执行器工作目录选择器" width="260"> | <img src="docs/images/requests.png" alt="HTTP 状态和流式响应进度" width="260"> | <img src="docs/images/console.png" alt="测试页面的脚本异常" width="260"> |

## 构建与运行

在安装了 Bash 和 Docker 的环境中运行以下命令。

```bash
bash build_apk.sh
```

在 Android 9 或更高版本的设备上安装 `out/GTools-Editor.apk`。首次启动时填写可信的编辑器完整网址，按系统返回键可打开设置侧栏。

## 许可证

本项目使用 [GNU General Public License v3.0](LICENSE)。
