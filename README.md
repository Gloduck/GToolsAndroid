# GToolsAndroid

English | [简体中文](README.zh-CN.md)

GToolsAndroid is an Android client for the [GTools code editor](https://github.com/Gloduck/GTools#code-editor). Connect to your own deployment and edit projects directly on your phone.

## Features

- Local folders and browser storage (OPFS)
- Screen rotation and external keyboard shortcuts
- Screenshot sharing for HTML and Markdown previews
- Local executor with regular and Root modes
- Network inspector and JavaScript console
- Background support for AI and executor tasks

## App Preview

<img src="docs/images/editor.png" alt="GTools editor in landscape with the AI assistant open" width="860">

| Working directory | Network requests | Console |
| --- | --- | --- |
| <img src="docs/images/directory.png" alt="Choose a working directory" width="260"> | <img src="docs/images/requests.png" alt="HTTP status and streaming progress" width="260"> | <img src="docs/images/console.png" alt="Script errors from a test page" width="260"> |

## Build and Run

With Bash and Docker installed, run the following command.

```bash
bash build_apk.sh
```

Install `out/GTools-Editor.apk` on a device running Android 9 or later. Enter the full URL of a trusted editor on first launch. Press Back to open the settings drawer.

## License

GToolsAndroid is licensed under the [GNU General Public License v3.0](LICENSE).
