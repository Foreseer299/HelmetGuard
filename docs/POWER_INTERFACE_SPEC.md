# HelmetGuard 功率检查（U14 · INA219）接口对接规范（App v2.6.3+）

本文档用于对接头盔底板 **U14 · INA219（I²C 地址 `0x40`，采样电阻 `R020 = 20 mΩ`）** 功率检查功能，同时覆盖：
1. **固件 / 嵌入式 BLE 线协议规范**（直接兼容 `HelmetDropDemo` 现有 24B 协议，最小只需改几行 C++）
2. **服务端 / 后端 HTTP JSON 接口规范**（供云端后端同学接收或查询头盔供电健康状态）

---

## 一、BLE 蓝牙线协议（头盔固件 → Android App）

App `v2.6.3+` 同时兼容 **旧版 24 字节基础帧** 与以下 **两种功率上报方式**（任选其一即可，推荐方式 A）：

### 方式 A（推荐，改动最小）：扩展 `0x01 Telemetry` 为 28 字节（或 30 字节）

沿用 `FFF1` 特征、帧头 `AA 55 01 01 <seq> <len>`、小端序（Little-Endian）与原有 CRC-8（多项式 `0x07`，初值 `0x00`，覆盖 `AA 55` 至 payload 末尾）。

在原有 24 字节遥测 payload 末尾追加 **4 字节**（`payloadLength = 0x1C = 28`，整帧 `35` 字节）：

| payload 偏移 | 类型 | 字段 | 单位 / 缩放 | 说明 |
|---:|---|---|---|---|
| `0..21` | 原有字段 | `ms` + `ax..yaw` | 与 v1 完全一致 | 无需改动 |
| `22` | `uint8` | `batteryPercent` | `0..100` (%) | `bit2 = 0` 时填 `0` |
| `23` | `uint8` | `statusFlags` | 位掩码 | 见下方状态位定义 |
| **`24..25`** | **`uint16` (LE)** | **`voltageMv`** | **`1 mV`** | 电池端估算电压，如 `3894` = `3.894 V` |
| **`26..27`** | **`int16` (LE)** | **`currentDeciMa`** | **`0.1 mA`** | 分流电流，如 `552` = `55.2 mA`（**正值=放电**，负值=外部充电；量程 `-3276.8 ~ +3276.7 mA`） |
| `28..29` *(可选)* | `int16` (LE) | `powerMw` | `1 mW` | 仅 `payloadLength = 30` 时使用；**28 字节模式下 App 自动按 `V × I` 计算 `mW`/`W`** |

#### `statusFlags`（偏移 `23`）位定义
- `bit0 (0x01)`：`imuHealthy` — IMU (`0x68`/`0x69`) 正常
- `bit1 (0x02)`：`calibrated` — 陀螺仪已校准
- `bit2 (0x04)`：`batteryValid` — 电池电压处于 `2.80 V ~ 4.35 V` 有效区间（USB 台架拔下电池测试时置 `0`，避免误报低电量）
- **`bit3 (0x08)`**：**`powerValid` — U14 · INA219 (`0x40`) 通信正常且无数学溢出 (`OVF=0`)**。注意：台架单独供电/拔电池测试时，可令 `bit2 = 0, bit3 = 1`，此时 App 设备页会显示 `0x40 正常` 及实时电压/电流/功率，而不会误报电池百分比。
- `bit4..7`：保留，填 `0`。

#### 固定校验向量（28 字节 Telemetry，`3.894 V` / `55.2 mA` / `87%` / `flags=0x0F`）
```text
Payload (28B): 04 03 02 01 64 00 38 FF D4 03 7D 00 1F FF 32 00 78 00 DD FF 84 03 57 0F 36 0F 28 02
Full Frame:    AA 55 01 01 2A 1C 04 03 02 01 64 00 38 FF D4 03 7D 00 1F FF 32 00 78 00 DD FF 84 03 57 0F 36 0F 28 02 4C
解析结果:      voltage = 3.894 V, current = 55.2 mA, power = 215 mW (214.95 mW), battery = 87%, flags = 0x0F
```

#### `HelmetDropDemo` 固件直接可用的 C++ 改动参考

1. **`Sensors.h` (`sensors::Power`)** —— 区分 `commOk`（`0x40` 通信正常）与 `valid`（锂电池在位）：
```cpp
struct Power {
  float volts = 0, mA = 0;
  uint8_t pct = 0;
  bool valid = false;   // 电池电量有效 (2.8V ~ 4.35V)
  bool commOk = false;  // U14 INA219 (0x40) 通信正常
  void update() {
    uint8_t sh[2], v[2], cfg[2];
    valid = false; commOk = false; pct = 0; volts = mA = 0;
    if (!read(0x40, 0, cfg, 2) || be16(cfg) != 0x399F ||
        !read(0x40, 1, sh, 2) || !read(0x40, 2, v, 2) || (v[1] & 1)) return;
    commOk = true;
    volts = (uint16_t(be16(v)) >> 3) * 0.004f + be16(sh) * 0.00001f;
    mA = be16(sh) * 0.5f; // R020 = 20 mOhm
    valid = volts > 2.8f && volts < 4.35f;
    if (valid) pct = uint8_t(lroundf(fminf(100.f, fmaxf(0.f, (volts - 3.30f) * 100.f / 0.90f))));
  }
};
```

2. **`DropCore.h` (`drop::telemetry`)** —— 扩展为 28 字节 payload（整帧 35 字节）：
```cpp
inline size_t telemetry(const Frame& s, uint8_t pct, uint8_t flags, float volts, float mA, uint8_t seq, uint8_t* out) {
  using namespace helmetguard;
  uint8_t p[28] = {};
  putU32Le(p, s.ms);
  float values[] = {s.ax, s.ay, s.az, s.gx, s.gy, s.gz, s.roll, s.pitch, s.yaw};
  for (unsigned i = 0; i < 9; i++) putI16Le(p + 4 + 2 * i, scaledI16(values[i], i < 3 ? 1000.f : 10.f));
  p[22] = (flags & 4) ? pct : 0;
  p[23] = flags & 0x0F;
  const uint16_t mv = (flags & 8) ? uint16_t(lroundf(fminf(65535.f, fmaxf(0.f, volts * 1000.f)))) : 0;
  const int16_t deciMa = (flags & 8) ? scaledI16(mA, 10.f) : 0;
  putU16Le(p + 24, mv);
  putI16Le(p + 26, deciMa);
  return encodeFrame(kTelemetry, seq, p, sizeof p, out, 35);
}
```
（对应 `AppLink.h` 中缓冲区改为 `uint8_t b[35];`，`HelmetDropDemo.ino` 中 `flags` 加上 `(power.commOk ? 8 : 0)` 即可。）

---

### 方式 B（可选低频方案）：保持 `0x01` 为 24 字节，每秒发 1 帧 `0x05 Heartbeat`（10 字节）

如果固件希望 25Hz 的 `0x01` 保持 24 字节不变，也可在 `1 Hz` 轮询 `power.update()` 时通过 `FFF2`（或 `FFF1`）发送 `type = 0x05`（`payloadLength = 10`，整帧 `17` 字节）：

| payload 偏移 | 类型 | 字段 | 单位 / 缩放 |
|---:|---|---|---|
| `0..3` | `uint32` (LE) | `deviceTimestampMs` | `1 ms` |
| `4` | `uint8` | `batteryPercent` | `0..100` |
| `5` | `uint8` | `statusFlags` | 同上（`bit2=batteryValid`, `bit3=powerValid`） |
| `6..7` | `uint16` (LE) | `voltageMv` | `1 mV` |
| `8..9` | `int16` (LE) | `currentDeciMa` | `0.1 mA` |

固定校验向量（10 字节 Heartbeat）：
```text
AA 55 01 05 2C 0A 04 03 02 01 57 0F 36 0F 28 02 73
```
App 收到后会自动在 5 秒有效期内将其叠加到实时遥测样本、首页卡片、设备健康检查与 CSV 记录中。

---

## 二、云端 / 服务端 HTTP JSON 接口规范（App → 后端服务）

App 端已在 `SensitivityPolicy.kt` 中预留 `PowerDiagnosticPayload` 与 `ThresholdSyncGateway.reportPowerHealth(...)`，后续接入后端服务器时采用如下标准 REST JSON 结构：

- **建议路由**：`POST /api/v1/helmets/power-diagnostics`
- **Content-Type**：`application/json; charset=utf-8`

### 请求体示例
```json
{
  "deviceName": "HelmetGuard-S3-E104",
  "deviceAddress": "AA:BB:CC:11:22:33",
  "deviceTimestampMs": 69120,
  "capturedAtMs": 1797945061000,
  "ina219Healthy": true,
  "batteryValid": true,
  "batteryPercent": 87,
  "voltageMv": 3894,
  "currentMa": 55.2,
  "powerMw": 215.0
}
```

### 字段约定
| 字段 | 类型 | 必填 | 说明 |
|---|---|---|---|
| `deviceName` | `string` | 是 | 头盔蓝牙广播名（如 `HelmetGuard-S3-E104`） |
| `deviceAddress` | `string \| null` | 否 | 设备 MAC 或标识 |
| `deviceTimestampMs` | `int64` | 是 | 头盔启动后毫秒计数 |
| `capturedAtMs` | `int64` | 是 | 手机采集 Unix 毫秒时间戳 |
| `ina219Healthy` | `boolean` | 是 | `true` 表示 `0x40` INA219 通信正常且未溢出 |
| `batteryValid` | `boolean` | 是 | `true` 表示独立锂电池在位且电量百分比有效 |
| `batteryPercent` | `int \| null` | 否 | `0..100`，`batteryValid=false` 时为 `null` |
| `voltageMv` | `int \| null` | 否 | 电池端估算电压（`mV`），`ina219Healthy=false` 时为 `null` |
| `currentMa` | `float \| null` | 否 | 分流电流（`mA`，正=放电，负=充电） |
| `powerMw` | `float \| null` | 否 | 实时整机功率（`mW`） |

### 实验 CSV 导出新增列（App v2.6.3+）
在「记录 → 导出 CSV」中，`battery,batteryValid` 之后已新增 4 列：
`powerValid,voltageMv,currentMa,powerMw`（旧 24B 固件连接时为空值，28B/30B 或 `0x05` 上报时自动写入实测值）。
