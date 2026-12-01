# 文献库 · 一手技术资料

核实过程中获取的一手文献（2026-10-03 落盘）。每件均经过真实性核实，对应结论可回溯。**引用外部报告的任何数据前，先查这里的原文。**

## 已存全文（5 件）

| 文件 | 文献 | 支撑的结论 | 核实状态 |
|---|---|---|---|
| `2023-东大AIST-SM3152-参考与指示电极漂移原位评估.pdf` | Shimodan 等，Sensors & Materials 35(1), 2023（东大/AIST/NARO） | **漂移主因=指示电极**（玻璃面杂质附着，灵敏度 57→37/49 mV/pH，可清洁恢复；最大漂移 0.68 pH@4 个月）——推翻外部报告"参考电极主因"的转述 | PDF 直读，逐句核实 |
| `2016-AIST-SM1289-固态pH传感器和牛瘤胃监测-EGFET.pdf` | Zhang/Lu/Okada/Itoh 等，Sensors & Materials 28(12):1273-1281, 2016 | EGFET 路线工程数据：10-15 µA/pH、感测面积 **12-78 mm²**、18 天<±0.1 pH、噪声 ±0.04、**3 光刻版工艺**、Ag/Si 参考电极、与 Well Cow ±0.3 对比 | PDF 直读，报告引用的 DOI 与面积数值有误（以本文为准） |
| `2023-IEEE-NIT-PVA水凝胶防IrOx生物污染.pdf` | Sharma 等，IEEE Sensors 2023（NIT Rourkela） | IrOx 抗生物污染：PVA 水凝胶涂层方案 | PDF 直读 ✓（2024 年阻抗谱续篇见下方存根） |
| `2010-Phillips-QLD-瘤胃pH无线遥测连续监测-WellCow-r093.pdf` | Phillips/Mottram 等，Animal Production Science 50:72-77, 2010（昆士兰大学+Well Cow） | 活体验收基准 r=0.93；约 40 天后漂移明显；Well Cow 商用史 | PDF 直读 ✓ |
| `2024-Vakulya-BME-多用途瘤胃胶囊传感器-Sensors全文.txt` | Vakulya 等，Sensors 24(21):6976, DOI 10.3390/s24216976（BME 布达佩斯，PMC11548120） | LoRaWAN 组网手册（SF10-12/51B/h/网关高处/放牧间歇）、nRF52840+AcSiP S62F、19Ah/14 年、心率 MLP、有意省略 pH 的原话、开源数据 | PMC 全文逐项核实 ✓ |

## 存根（无开放全文，引用时以链接+已核摘录为准）

| 文献 | 正确坐标 | 关键已核事实 | 获取状态 |
|---|---|---|---|
| Zea 等，ACS Appl. Mater. Interfaces 2019 | DOI 10.1021/acsami.9b03085 | **IrOx 71.3±0.3 mV/pH（pH 2-11）+ 超 1 年稳定**（摘要原文） | 付费墙；摘要已核（EuropePMC） |
| Hong/Lee 等，IrOx 纳米针电沉积 | **J. Electroanal. Chem. 2025, 979:118921**（釜山大学；非外部报告所写 S&B 2024） | 纳米针结构存在；农机学报 2025 亦引用 | 付费墙，无 OA |
| Han 等，J. Dairy Sci. 2022 综述 | DOI 10.3168/jds.2021-20576 | 商用六家格局表的出处；单元格已用官方渠道交叉核对（LiveCare 两格有误） | 无 OA 副本 |
| 农机学报 2022（LabSen331 验证链） | j-csam.org 20220231 | AD8603+AD7792+STM8L151 链路、pH<±0.02 | CNKI 付费墙 |
| 农机学报 2025（间断式参比液） | CNKI NYJX202503039 | 2 年/0.11 pH——**待全文核验（待核验清单 #1）** | CNKI 付费墙 |
| IEEE 2024 PVA 阻抗谱续篇 | doi 10.1109/（IEEE 10325290 为 2023 篇） | 机理：涂层控制界面阻抗衰减维持灵敏度 | 付费墙（摘要已核） |
| PMC 2025 瘤胃内监测技术评估综述 | pmc.ncbi.nlm.nih.gov/articles/PMC12080545 | Moonsyst=玻璃头电极（4 液接界）原文；smaXtec"专有 mV→pH"表述 | 在线可读，无本地全文 |
| FFTC 项圈中继（日本） | ap.fftc.org.tw/article/1624 | 429MHz 直发不可靠→项圈中继实证 | 网页 |

## 供应商/竞品官方资料

- smaXtec 官方数据单+产品照片 → `../竞品资料/`
- Moonsyst 官网（moonsyst.com）：匈/爱双址、电池 6+ 年、100×32/~200g、有 ORP 产品线
- UlikeKorea LiveCare 官方 B2B（buykorea.org / gobizkorea.com）：110×40×40mm/260g、电池 max 5 年、pH/活动/饮水（**无 pH 寿命官方口径**）
- Microelectrodes Inc：**2025-06-27 停业公告**（microelectrodes.com，MI-414 停产证据）


## 专利档案（2026-10-03 第二轮检索，均经 Google Patents 原页核实）

| 专利 | 权利人 | 状态 | 要点与我方含义 |
|---|---|---|---|
| **US9504231B2 / EP2519098B1**（WO2011079338，AT 优先权 2009-12-30） | **smaXtec animal care GmbH**（Vivatis/VITAVIS 辗转转让，发明人 Rosenkranz/Fallast=创始团队） | Active，US 至 **2033-03-14** | **smaXtec 胶囊专利本尊**：宽泛覆盖"至少一个生理参数"（说明书例举 pH/温度/压力/电导率/氨/VFA）；结构=金属/Kevlar 空心咬合保护罩包电池兼配重+罩外曲折天线+433/315MHz+外触点/磁激活。**未描述 pH 电极结构**（其电极类型在专利层也不披露）。**族内无 CN 同族**（WO/EP/US/CA/BR/RU/UA/AT）→ 我方国内销售此族无阻；出口 EU/US 需 FTO 精查 |
| **EP2720532B1 / US9808181B2 / CN103747672B**（WO2012173502，NZ 优先权 2011-06-16） | **Kahne Ltd**（新西兰，发明人 Mallinson/Laporte-Uribe） | EP/CN 授权，约至 **2032-06-15** | 瘤胃**背囊**滞留（弹性翼片+<100g 浮力定位）、测**温度+pH+氧化还原**三参数、热力学推导（rH/ppH2/f(O2)/ΔG）。**有中国同族 CN103747672B 有效** → 我方国内销售 FTO 高优先项（待核验 #12） |
| **EP1204311B1**（NL 优先权 1999-08-19） | NEDAP NV（荷兰） | **已过期**（2020-08，各地欠费提前失效） | 无电池光化学 pH 膜 bolus+谐振电路询问场读取+喂料站联动控料——**光学+无源组合的公版先例（1999 年即有），现可自由使用** |
| JP5569911B2 | （日本） | 有效（未细查） | **可回收式**瘤胃 pH 检测装置（含回收方法）——"取出复校"思路的先例 |
| US20020128542A1 / CN116448867A | （既有登记） | — | 光学指示剂免校准 / 磁致伸缩无源（前轮已录） |
