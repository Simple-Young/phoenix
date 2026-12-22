# Phoneix

全志（Allwinner / Sunxi）IMG 固件烧录工具的安卓版：手机通过 OTG 线给全志板子烧固件，不需要电脑。

协议与流程移植自 OpenixSuit 的开源后端（[libefex](https://github.com/YuzukiTsuru/libefex) 和
[OpenixCLI](https://github.com/YuzukiTsuru/OpenixCLI)，均为 MIT），Kotlin + Jetpack Compose 实现。

## 功能

- 读取全志 IMAGEWTY 格式固件（头版本 v1 / v2 / v3），显示分区表
- 一键进烧录模式：板子正常运行时接上手机、点"开始烧录"，Phoneix 通过 ADB 执行 `reboot efex` 让它自己重启进烧录模式，
  再检测它以 FEL / FES 模式重新出现后自动开始（与 PhoenixSuit 的"一键刷机"相同，App 内置 ADB 主机端，不需要电脑和 adb）
- 先点"开始烧录"再接设备也行：烧录页会等设备接入（最多 10 分钟），检测到后自动开始
- 设备在 FEL（BROM）模式时自动引导：fes1 初始化 DRAM → 加载 U-Boot → 等设备以 FES 模式重新出现
- 设备已在 FES（U-Boot）模式时直接烧写
- 四种模式：指定分区 / 保留数据升级 / 分区擦除升级 / 全盘擦除升级
- 烧写后回读校验（可关）；烧录前按固件自带的校验文件预检镜像完整性
- 烧录完成后重启 / 关机 / 保持
- 中文 / 英文界面；日志与 USB 帧跟踪可导出，便于和电脑端抓包对照

## 构建

```bash
JAVA_HOME=<JDK 17> ANDROID_HOME=<Android SDK> ./gradlew assembleDebug
# 产物：app/build/outputs/apk/debug/app-debug.apk
```

要求 SDK Platform 35、Build-Tools 34.0.0；`local.properties` 里写 `sdk.dir`。

## 测试

```bash
./gradlew testDebugUnitTest
# 可选：用一份真实固件跑解析 / 校验和用例
./gradlew testDebugUnitTest -Pphoneix.testImage=/path/to/firmware.img
```

也可以在电脑上对着真实的板子跑 App 里的同一份烧录代码（`RealBoardTest`）：`tools/usbproxy.py` 用 pyusb 把 FEL / FES 设备的
bulk 端点转发到本地 TCP，测试经它走完和手机上一样的流程，日志与每一帧 USB 收发都可以写出来：

```bash
# FEL 设备默认只有 root 能写（0664），先加一条 udev 规则并重新插拔板子
echo 'SUBSYSTEM=="usb", ATTR{idVendor}=="1f3a", ATTR{idProduct}=="efe8", MODE="0666"' | \
  sudo tee /etc/udev/rules.d/99-sunxi-fel.rules && sudo udevadm control --reload-rules
python3 -I tools/usbproxy.py &
./gradlew testDebugUnitTest --tests '*RealBoardTest.verifyTheRealDevice*' -Pphoneix.board=/path/to/fw.img -i   # 只握手
./gradlew testDebugUnitTest --tests '*RealBoardTest.flashTheRealDevice*' -Pphoneix.board=/path/to/fw.img \
    -Pphoneix.boardLog=/tmp/board.log -i                                                                      # 完整烧录
```

`tools/adb-handshake.py` 则是把 `AdbClient` 的握手和 `reboot:efex` 原样对着运行中的板子发一遍（同样需要先停掉 adb server）。

没有全志设备时，debug 包自带演示入口，可以在模拟器上检查烧录页、结果页和前台服务：

```bash
adb shell am start -n com.atlantz.phoneix/.MainActivity --es phoneix.demo flash   # 脚本化：烧录成功
adb shell am start -n com.atlantz.phoneix/.MainActivity --es phoneix.demo warn    # 完成但回读校验告警
adb shell am start -n com.atlantz.phoneix/.MainActivity --es phoneix.demo fail    # 中途失败
adb shell am start -n com.atlantz.phoneix/.MainActivity --es phoneix.demo service --es phoneix.file <应用私有目录里的固件>
# 上面这条走的是真实前台服务：没有设备时会停在"等待设备接入"，点取消即可
```

## 发版

版本号在 `app/build.gradle.kts` 的 `versionName`。把对应的 `v<版本>` 标签推上去就会自动发版（`.github/workflows/release.yml`）：
JVM 单元测试 → 构建 release / debug 包 → 校验签名与版本 → 创建 GitHub Release，上传两个 APK 和 `SHA256SUMS`。
发布说明取 `CHANGELOG.md` 里 `## v<版本>` 那一节。

```bash
git tag -a v0.1.1 -m "Phoneix v0.1.1" && git push origin v0.1.1
```

要重新发布某个版本：在 Actions 页面手动运行 release 工作流，选那个标签。

没有配置签名时，release 包用 debug 签名——CI 上每次运行都是新的密钥，装过旧版的手机要先卸载才能装新包。
要固定签名，在仓库 Settings → Secrets and variables → Actions 里加四个 Secret（密钥库和口令不进仓库）：

| Secret | 内容 |
|---|---|
| `RELEASE_KEYSTORE_BASE64` | 密钥库文件的 base64（`base64 -w0 phoneix-release.jks`） |
| `RELEASE_KEYSTORE_PASSWORD` | 密钥库口令 |
| `RELEASE_KEY_ALIAS` | 密钥别名 |
| `RELEASE_KEY_PASSWORD` | 别名的口令 |

本地出 release 包时，把同样的四项写进 `~/.config/phoneix/signing/release-signing.properties`
（`storeFile` / `storePassword` / `keyAlias` / `keyPassword`），或者用环境变量 `PHONEIX_SIGNING` 指向这个文件；
没有这个文件时同样退回 debug 签名。

## 使用

1. 把固件 `.img` 放到手机存储。
2. 板子用 OTG 线接手机（正常运行、FEL 或烧录模式都行）；建议给板子外接供电。
   小米 / Redmi 手机如果设置里有 OTG 开关，需要先打开。
3. 打开 Phoneix，选择固件，检查分区表，选模式和选项。弹出 USB 授权时点"允许"。
4. 点"开始烧录"。板子正常运行时会先通过 ADB 让它重启进烧录模式（日志里能看到 `reboot efex`）。
   设备也可以晚一点再接：烧录页会等它，检测到后自动开始。
5. 烧录中设备会重新枚举（ADB / FEL → FES），系统会再弹 USB 授权，点"允许"。
6. 结果页显示成功 / 校验告警 / 失败原因；可以导出日志。

## 让设备进入烧录模式

Phoneix 最终只和两种状态的设备打交道，USB 上都是 `1f3a:efe8`：

| 状态 | 设备在跑什么 | 怎么进去 |
|---|---|---|
| FEL | SoC 内部 BROM | 断电，按住 FEL/BOOT 键再上电；或存储里的启动镜像损坏时自动进入 |
| FES | U-Boot 的 USB 烧录模式 | 由设备自己重启进入：`adb reboot efex`、串口控制台的 `reboot efex`、固件自带的升级入口；PhoenixSuit / Phoneix 在 FEL 下引导 U-Boot 后也是这个状态 |

两种都能直接烧：FEL 时 Phoneix 自己把 fes1 和 U-Boot 引导起来再进 FES。

"一键刷机"是第三种状态——设备正在正常运行，USB 上露出的是 **ADB 接口**（`ff/42/01`）。
PhoenixSuit 的做法是自带 `adb.exe`，点升级后执行 `adb reboot efex`，线上就是一次 ADB 握手加一条
`OPEN reboot:efex`，设备上的 adbd 收到后让自己重启进烧录模式。Phoneix 内置了这一小段 ADB 主机端
（`adb/AdbClient.kt`），不用电脑也不依赖 adb：

- 识别：带 ADB 接口，且是全志 RTOS / Tina 的 adbd 默认 VID/PID `18d1:d002`，或描述符里写着 Allwinner / Tina / sunxi。
  R128 的 FreeRTOS 固件（R11 这类板子）就是这种：adbd 在 `rv-lpsram` 分区的镜像里，串口控制台是接到它上面的。
- 不做 RSA 授权：全志 RTOS / Tina 的 adbd 不要求授权；安卓手机、平板的 adbd 要求授权，这条路用不了，也不会去碰它们。
- 失败不影响烧录：ADB 这条路走不通（设备不响应、被拒绝授权）时只在日志里告警，继续等设备以 FEL / FES 模式接入。

线上细节是照着安卓自带的 adb 主机端（AOSP `transport_usb.cpp` / `transport.cpp`）来的。R128 的 adbd（全志自己移植的
`AW-V1.1.6`，协议版本 `0x01000000`）对每一条都很敏感，下面几条都是在它上面踩出来的：

- **消息头和负载分两次 USB 传输发**（`UsbConnection::Write` 就是分两次写的）。它在设备端一次只读一个包：
  头和负载合成一个包发过去，负载就丢了，读错位之后它就再也不收数据。
- **校验和按对方的协议版本决定**（AOSP `send_packet`）：`0x01000001` 起只有 CNXN / AUTH 还带逐字节校验和，
  更老的设备每一条都带。R128 的 adbd 收到校验和不对的 OPEN 会记 `check data failed`、直接停掉接收线程——
  表现就是"握手成功，但 reboot:efex 没反应，之后 adbd 不再收数据"。
- **一定先发 CNXN**：连上先把设备自己发的、或上一轮没读走的数据清掉，但不拿它当应答；连没连上以我们发出 CNXN 之后
  收到的应答为准，然后留半秒再发命令。CNXN 每隔 3 秒重发一帧，最长 30 秒；设备中途掉线立即报错。
- **`reboot efex` 进入的 FEL 只停留十来秒**：没有主机来连，板子就继续正常启动（实测 12 秒后以 ADB 设备回来）。
  所以板子回来时如果没来得及授权，Phoneix 会再让它重启一次；两次触发之间留 10 秒起、逐次翻倍的间隔
  （冷启动后 adbd 有时要过一两分钟才开始收数据）。

## 代码结构

| 目录 | 内容 | 移植自 |
|---|---|---|
| `efex/` | AWUC/AWUS 帧、FEL / FES 命令、BulkTransport 抽象 | libefex `efex-protocol.h` `efex-usb.c` `efex-fel.c` `efex-fes.c` |
| `firmware/` | IMAGEWTY 镜像读取、eGON / U-Boot 头、MBR、sys_partition、dlinfo、sparse | OpenixCLI `firmware/` `config/`，OpenixIMG |
| `flash/` | 烧录编排：FEL 引导、重连、擦除标志、MBR、分区规划与下载、Boot 组件、收尾；完整性预检；超时 | OpenixCLI `flash/` `fel_handler/` `fes_handler/` |
| `usb/` | 安卓 USB 传输（≤16KiB 分块；安卓 10 及更早的系统上读超时也返回 -1，设备还在就按"没读到"处理）、设备枚举与权限、SAF 文档读取 | — |
| `service/` | `connectedDevice` 前台服务：唤醒锁、进度通知 | — |
| `adb/` | ADB 主机端的一小段：CNXN 握手、OPEN `reboot:efex`（不依赖 adb，也不做 RSA 授权） | Android adbd 的线协议（adb.h / transport.h） |
| `ui/` | 准备页 / 烧录页 / 结果页 | — |

纯 Kotlin 的 `efex/` `firmware/` `flash/` `adb/` 不依赖安卓，可在 JVM 上单测；平台差异都收在 `DeviceBackend`、`BulkTransport`、`ImageSource` 三个接口后面。

## 烧录流程

```
准备固件（不碰设备）：读 fes1 / U-Boot / sys_config / MBR → 规划分区 → 按校验文件预检
等待设备接入（已接着就立即继续；最多 10 分钟，设备在却一直握手不上则 60 秒后报错，拒绝 USB 授权立即停止）
  期间看到正在正常运行的全志设备（ADB 接口）→ 握手后发送 reboot:efex，等它以烧录模式重新出现
  （最多试 3 次；失败只告警，仍然等设备手动进入烧录模式）
打开设备并握手（VERIFY_DEVICE）
├ 设备在 FEL：fes1 写入并执行 → 轮询 DRAM 初始化标志
│            写 DTB / sys_config / board_config → 写 U-Boot（work_mode 改为 USB 烧录）→ 执行
│            等设备以 FES 模式重新出现（期间要重新申请 USB 权限）
└ 设备在 FES：查询启动模式 / 存储类型 / 容量
             发送擦除标志 → 写 MBR → 逐个写分区（raw 或 Android sparse，扇区寻址，64KiB 分块）
             写 Boot1 / Boot0 → 通知设备重启 / 关机
```

分区从哪里取、怎么校验：

- 新固件带 `dlinfo.fex`（下载清单）时以它为准：每个分区对应哪个镜像条目、用哪个校验文件；
  这类固件里的 `sys_partition.fex` 常常只是过期模板。没有 dlinfo 时退回按 `sys_partition.fex` 规划。
- 分区起始扇区一律以 MBR 为准。
- 校验文件（`Vxxx.fex`）是镜像的 add_sum（小端 32 位字累加）。烧录前用它预检镜像本身，
  烧录后让设备回读算出 media_crc 再比对。

## 已验证 / 未验证

已验证：

- 128 个 JVM 单测：帧字节、64KiB 分块与 FINISH 标志、操作总超时、镜像解析（含一份真实 R128 固件）、
  dlinfo / MBR / sys_partition / sparse、分区规划四种模式、用假设备回放整条烧录流程并核对写入内容、
  先开始后接设备 / 等待超时 / 拒绝授权 / 等待中取消、ADB 握手与 reboot:efex 的帧字节、头 / 负载分包、
  按对方版本带校验和、拆包粘包、握手重发与超时、运行中的设备经 ADB 重启进烧录模式、日志开头写明烧录选项。
- 真实板子（R128-S2，R11）：电脑上确认它正常运行时以 ADB 设备（`18d1:d002`，Allwinner / Tina）出现，
  `adb shell` 进去就是固件的控制台（FreeRTOS 命令行，有 `reboot` / `upgrade` / `boot_reason` 等），
  adbd 的 CNXN 版本是 `0x01000000`、maxdata 4096，不要求授权。
- 电脑上用系统自带的 adb 对这块板子执行 `adb reboot efex`：命令返回后 ADB 设备消失，1.4 秒后板子以 FEL 模式
  （`1f3a:efe8`，全速 USB，bulk OUT `0x01` / IN `0x82`，64 字节包）重新出现——"一键刷机"的入口在它身上是通的。
- ADB 帧格式对着真实的安卓 adbd（Redmi Note 7）从电脑上发过：CNXN 发出后对方按协议回了 AUTH（要求授权），
  说明小端头 + 逐字节校验和的帧是对的；App 里的 [AdbClient] 发的是同样的字节。
- Android 14 模拟器：三个页面、真实固件的解析与预检、前台服务与通知的完整路径（到"未检测到设备"为止）。
- Redmi Note 7（Android 10 / MIUI 12.5）：经系统文件选择器选固件 → 固件检查通过 → "开始烧录"可点；
  真实固件走完整服务路径，"未接设备 → 等待设备接入（倒计时）→ 取消"全流程，前台服务随之退出；
  adbd 不响应时在 30 秒后给出明确提示并按次数重试。
- **手机 + 真实板子（R128-S2，R11）一键烧录全流程**：运行中的板子接上手机 → 点开始 → Phoneix 经 ADB 发 `reboot:efex`
  （1.1 秒内收到应答）→ 板子 3 秒后以 FEL 出现 → fes1 初始化 DRAM → 加载 U-Boot → 7 秒后以 FES 重新出现 →
  查询 / 擦除标志 / 写 MBR → 逐个烧写 9 个分区并回读校验 → Boot1 / Boot0 校验成功 → 板子自行重启、正常以 ADB 设备启动。
  结果页：**烧录成功，用时 1:24**；导出的报告 `result: FINISHED (verificationFailures=0)`，9 个分区（env、env-redund、
  arm-lpsram、rv-lpsram、dsp-hpsram、rtos-xip、recovery、config、UDISK，共 10065165 字节）逐个"校验通过"，约 350 KB/s。
  其中写 MBR 那一步设备用了 40 秒才应答（推测是擦除类模式下 U-Boot 这时整片擦除 16MB NOR），在 60 秒的单次传输时限内。

尚未验证：

- 真板上只跑过擦除类模式（分区擦除或全盘擦除之一；那次的日志还没记模式，所以分不清是哪个）。指定分区、保留数据升级
  （跳过 UDISK）、另一种擦除模式在真板上都还没跑过，只有假设备回放和用真实固件做的规划用例。
- 更大容量的 flash 在擦除类模式下，写 MBR 后的等待可能超过 60 秒的单次传输时限（16MB NOR 用了 40 秒）；
  这种情况还没有遇到过，遇到了会在"下载 MBR"阶段报超时。
- 这块板子冷启动后 adbd 可能有一阵子完全不响应（电脑上系统自带的 adb 也显示 offline、写入超时，几分钟后才恢复；
  热重启后立即正常）。Phoneix 遇到这种情况会告警并按 10 / 20 / 40 / 80 秒的间隔重试，日志里提示重新插拔。
- Android 14 起前台服务类型的前提条件只在插着设备时满足，设备晚接入时会自动补成前台服务，
  这条分支只在模拟器上见过回退路径。
- 这块板子的 adbd 不太结实：收到头和负载合在一个包里的消息、或者校验和不对的消息之后，就不再接收数据，
  要拔插一次才恢复。Phoneix 按安卓 adb 主机端的方式分两次写、按对方版本带校验和；中途取消、
  系统收回 USB 权限这类情况会不会把它弄成这样，还没有验证。

## 限制

- 不支持加密固件。
- ADB 只做到让设备 `reboot efex`，不实现 RSA 授权，也不支持要求授权的设备（安卓手机 / 平板）；没有串口功能。
- 日志与部分错误信息是中文（移植代码里的常量），英文界面下这些内容仍为中文。
- 首版只做全志 IMG 固件烧录，OpenixSuit 的其它工具（卡制作、镜像打包等）不在范围内。
