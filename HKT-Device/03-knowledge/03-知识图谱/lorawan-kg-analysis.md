# LoRaWAN 产品研发文档知识图谱 — 跨文档分析报告

> 生成日期：2026-08-06 | 知识图谱系统：http://172.22.1.123:13031

## 概述

本报告对5份LoRaWAN产品研发计划文档进行了深度理解与结构化抽取，构建了包含 **155个实体、1195条三元组** 的知识图谱，并通过SPARQL端点提供查询能力。

---

## 一、5份文档概览

| 文档 | 文件名 | 引用数 | 第一优先产品 | 归属公司 | 市场数据口径 |
|---|---|---|---|---|---|
| doc1 | 2026-08-06-LoRaWAN产品研发计划-市场扫描与技术攻关.md | 28 | 智能水表+漏损(P0) | 通用 | $52亿→$1633亿, 41.1% CAGR (FMI) |
| doc2 | lorawan-product-rd-plan.md | 10 | 智能表计(优先级最高) | HKT | $52亿→$1633亿, 41.1% CAGR (FMI) |
| doc3 | LoRaWAN产品研发计划汇报材料.md | 71 | IAQ环境传感器(第一优先) | HKT | 多源交叉(SNS/Fortune/Market.us) |
| doc4 | 基于LoRaWAN技术的产品研发计划汇报材料.md | 120 | 资产追踪(第一优先级) | 通用 | $28.5亿→$69.2亿, 13.5% CAGR (PW Consulting) |
| doc5 | lorawan-market-tech-report.html | 10 | IAQ传感器(综合4.6分) | 华宽通 | $58.6亿→$139.8亿, 10.14% CAGR (弈赫) |

---

## 二、跨文档关键发现

### 发现1：市场规模数据口径矛盾（contradiction）

5份文档引用了5种不同的市场规模数据，根源在于统计边界的差异：

| 来源 | 基期 | 预测期 | CAGR | 统计范围 |
|---|---|---|---|---|
| FMI (doc1/2) | $52亿(2025) | $1633亿(2035) | 41.1% | LoRaWAN整体(硬件+平台+服务) |
| SNS Insider (doc3) | $52亿(2025) | $1641亿(2035) | 41.2% | 同上 |
| Fortune BI (doc3) | $108.8亿(2025) | $1447亿(2034) | 33.3% | LoRa/LoRaWAN IoT(更宽口径) |
| PW Consulting (doc4) | $28.5亿(2025) | $69.2亿(2032) | 13.5% | LoRa终端细分(最窄口径) |
| 弈赫咨询 (doc5) | $58.6亿(2025) | $139.8亿(2034) | 10.14% | LoRaWAN(中等口径) |

**洞察**：口径差异源于"LoRaWAN整体市场"vs"LoRa终端细分市场"vs"LoRa传感器细分"的统计边界不同。引用时应明确口径边界。

### 发现2：第一优先产品方向分歧（contradiction）

| 文档组 | 第一优先 | 评估逻辑 | 依据 |
|---|---|---|---|
| doc1/2 | 智能水表 | 市场规模优先 | 水表占LoRaWAN应用21.7%最大份额 |
| doc3/5 | IAQ传感器 | 能力匹配优先 | 与现有技术资产复用度最高 |
| doc4 | 资产追踪 | 增长潜力优先 | CAGR 18.5%增长确定性最强 |

**洞察**：三者互补而非互斥。建议综合策略：IAQ为近期可落地产品(已有基础)，水表为中期战略方向(需MID认证)，资产追踪为增量扩展方向。

### 发现3：技术方案高度共识（consensus）

全部5份文档一致认同以下技术方案：

- **覆盖扩展**：TS011-1.0.1 LoRaWAN Relay + LoRa Basics Modem v4 (SWL2001)
- **芯片选型**：SX1262(通用传感器) / LR1110-LR1121(追踪类) / LR2021(高数据率)
- **稳定性**：ADR自适应速率 + 确认上行重传 + 看门狗自愈
- **数据增强**：二进制编码 + Delta差值 + 边缘预处理 + Store-and-Forward缓存

### 发现4：差异化技术贡献（complement）

| 文档 | 独特贡献 |
|---|---|
| doc3 | 最系统的学术引用(JISA/MDPI/ACM论文)；LZW/Huffman/CMIX压缩算法性能对比 |
| doc5 | 唯一提供完整通信状态机(Mermaid图)；四级分级自愈框架；统计聚合+趋势编码三策略 |
| doc4 | 语义级数据压缩(TinyML LSTM <12KB)；ZML-ChunkLoRa自适应分包 |

---

## 三、知识图谱实体统计

| 实体类型 | 数量 | 示例 |
|---|---|---|
| Technology (技术方案) | 20 | ADR, Relay TS011, Delta编码, 边缘计算 |
| DataSource (数据来源) | 20 | FMI, GMI, SNS, Fortune, 弈赫, JISA, ACM |
| Company (公司机构) | 19 | Semtech, Milesight, Abeeway, Dragino, RAK |
| MarketMetric (市场指标) | 17 | 全球市场规模, 水表CAGR, 资产追踪增速 |
| Standard (技术标准) | 16 | TS011-1.0.1, EPBD, EN14604, EN16798 |
| ProductRecommendation (产品推荐) | 16 | P0水表, 第一IAQ, 第一资产追踪 |
| MarketSegment (市场品类) | 12 | 智能水表, 资产追踪, IAQ, 畜牧 |
| Chip (芯片选型) | 9 | SX1262, LR1110, LR1120, LR2021 |
| CrossDocAnalysis (跨文档分析) | 8 | 市场口径矛盾, 优先级分歧, 技术共识 |
| Region (区域) | 6 | 欧洲868MHz, 北美915MHz, 中东 |
| SourceDocument (源文档) | 5 | doc1-doc5 |
| ImplementationPlan (实施路线) | 4 | doc1集成路径, doc3四层框架, doc5三阶段 |
| TechProblem (技术痛点) | 3 | 掉线, 数据量不足, 覆盖盲区 |
| **合计** | **155** | |

---

## 四、系统访问方式

| 入口 | URL | 说明 |
|---|---|---|
| Web可视化 | http://172.22.1.123:13031 | Nginx服务，图谱视图+文档总览+SPARQL控制台 |
| SPARQL端点 | http://172.22.1.123:13030 | Python rdflib服务，直接查询 |
| 健康检查 | http://172.22.1.123:13030/health | 返回三元组数量 |

### SPARQL示例查询

查询所有产品推荐方向：
```sparql
PREFIX kg: <http://kg.lorawan-rd.com/ns#>
SELECT ?priority ?product ?rationale WHERE {
  ?p a kg:ProductRecommendation .
  ?p rdfs:label ?product .
  ?p kg:priorityLevel ?priority .
  OPTIONAL { ?p dct:description ?rationale }
} ORDER BY ?priority
```

按文档过滤实体：
```sparql
PREFIX kg: <http://kg.lorawan-rd.com/ns#>
SELECT ?label ?type WHERE {
  ?e a ?class . ?e rdfs:label ?label .
  ?e kg:provenance ?prov .
  FILTER(CONTAINS(?prov, "doc1"))
  BIND(REPLACE(STR(?class), ".*#", "") AS ?type)
}
```

---

## 五、技术架构

| 组件 | 技术 | 说明 |
|---|---|---|
| RDF存储+SPARQL | Python rdflib 7.6.0 | 内存图存储，1195条三元组 |
| Web服务 | Flask 3.1.2 | SPARQL端点 + 静态文件服务 |
| 可视化前端 | Cytoscape.js 3.28.1 | 力导向图，节点按类型着色 |
| 反向代理 | Nginx Alpine | 13031端口，代理SPARQL到13030 |
| 图谱数据 | Turtle (.ttl) | 52KB，13类实体，15种关系 |
