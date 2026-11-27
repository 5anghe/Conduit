# Conduit 项目约定

Conduit Android 客户端的仓库是 [5anghe/Conduit](https://github.com/5anghe/Conduit)。开始工作前，用 `git remote get-url origin` 确认当前检出对应这个仓库。

- 本地工作到源码修改和静态核对为止。禁止本地编译，禁止打包 APK。任何会触发编译或打包的测试、检查和脚本也要跳过。
- 完成代码修改后，等待用户明确要求提交或推送。只有用户要求推送时，才把已授权的改动推送到 Conduit 仓库。
- 推送到 `main` 后，由 GitHub Actions 的 `Build Android APKs` 工作流编译并打包。工作流定义见 [.github/workflows/android.yml](.github/workflows/android.yml)。
