# 更新日志

每个版本一节，标题是发布标签（`.github/workflows/release.yml` 会把对应的一节当作发布说明）；最新的在最上面。

## v0.1.0 — 2026-12-22

全志（Allwinner / Sunxi）IMG 固件烧录工具的安卓版：手机通过 OTG 线给全志板子烧固件，不需要电脑。
协议与流程移植自 OpenixSuit 的开源后端（libefex / OpenixCLI，MIT）。首个版本。

### 功能

- 读取全志 IMAGEWTY 格式固件（头版本 v1 / v2 / v3），显示分区表
- 一键进烧录模式：板子正常运行时接上手机、点"开始烧录"，Phoneix 通过 ADB 执行 `reboot efex`（与 PhoenixSuit 的"一键刷机"相同）
- 设备在 FEL 模式时自动引导 fes1 → U-Boot → FES；已在 FES 模式时直接烧写
- 四种模式：指定分区 / 保留数据升级 / 分区擦除升级 / 全盘擦除升级
- 烧写后回读校验；烧录前按固件自带的校验文件预检镜像完整性
- 烧录完成后重启 / 关机 / 保持；日志与 USB 帧可导出
- 中文 / 英文界面

### 下载

| 文件 | 说明 |
|---|---|
| `phoneix_v0.1.0.apk` | 开启了代码压缩的 release 包（约 1.1 MB） |
| `phoneix_v0.1.0_debug.apk` | 调试包（约 16 MB），带演示入口 |

要求 Android 8.0（API 26）及以上，手机需要支持 USB OTG。

### 已验证

- 128 个 JVM 单测（含用真实 R128 固件做的解析 / 规划用例）
- Redmi Note 7（Android 10 / MIUI 12.5）+ R128-S2（16MB SPI NOR，FreeRTOS 固件）一键烧录全流程：
  运行中的板子经 ADB 进入烧录模式 → 9 个分区逐个回读校验通过 → 用时约 1 分 24 秒 → 板子重启后正常运行

### 尚未验证

- 真板上只跑过擦除类模式；指定分区、保留数据升级（跳过 UDISK）还没有在真板上跑过
- 完整烧录是在 debug 包上验证的；release 包只验证到启动、选固件、固件检查通过
- 其它 SoC、其它存储类型（NAND / eMMC / SD 卡）和更大容量的 flash 没有试过

### 限制

- 不支持加密固件
- 通过 ADB 进烧录模式只适用于不要求授权的 adbd（全志 RTOS / Tina），安卓手机 / 平板不行
- 日志与部分错误信息只有中文

使用方法和注意事项见 [README](https://github.com/Simple-Young/phoenix#readme)。
