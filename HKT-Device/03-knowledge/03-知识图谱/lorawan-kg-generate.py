#!/usr/bin/env python3
"""Generate LoRaWAN knowledge graph TTL data from 5 source documents."""
from pathlib import Path

NS = "http://kg.lorawan-rd.com/ns#"

def lit(v):
    v = str(v).replace('\\', '\\\\').replace('"', '\\"')
    return f'"{v}"'

class Graph:
    def __init__(self):
        self.blocks = []
    def add(self, subject, triples):
        self.blocks.append((subject, triples))
    def has(self, uri):
        return any(s == uri for s, _ in self.blocks)
    def render(self):
        lines = [
            "@prefix kg: <{}> .".format(NS),
            "@prefix rdf: <http://www.w3.org/1999/02/22-rdf-syntax-ns#> .",
            "@prefix rdfs: <http://www.w3.org/2000/01/rdf-schema#> .",
            "@prefix owl: <http://www.w3.org/2002/07/owl#> .",
            "@prefix xsd: <http://www.w3.org/2001/XMLSchema#> .",
            "@prefix dct: <http://purl.org/dc/terms/> .",
            "",
            "<{}> a owl:Ontology ;".format(NS),
            '    rdfs:label "LoRaWAN Product R&D Knowledge Graph" ;',
            '    dct:created "2026-08-06"^^xsd:date .',
            "",
        ]
        for subject, triples in self.blocks:
            lines.append(subject)
            for i, (pred, obj) in enumerate(triples):
                sep = " ;" if i < len(triples) - 1 else " ."
                lines.append("    {} {}{}".format(pred, obj, sep))
            lines.append("")
        return "\n".join(lines)

g = Graph()

# === ONTOLOGY: Classes ===
for cls, lbl, desc in [
    ("SourceDocument","源文档","5份LoRaWAN产品研发计划源文档之一"),
    ("MarketSegment","市场品类","LoRaWAN终端产品的市场品类"),
    ("MarketMetric","市场指标","市场规模/增长率/设备部署量"),
    ("Region","目标区域","产品面向的地理区域及频段"),
    ("ProductRecommendation","产品推荐","文档给出的产品方向建议"),
    ("TechProblem","技术痛点","LoRaWAN终端共性技术问题"),
    ("Technology","技术方案","解决技术痛点的具体手段"),
    ("ChipOrModule","芯片与模组","LoRa射频芯片/SoC/通信模组"),
    ("Standard","技术标准","LoRaWAN/行业相关标准法规"),
    ("Company","公司机构","产业链相关公司/组织"),
    ("DataSource","数据来源","市场报告/学术文献/白皮书"),
    ("ImplementationPlan","实施路线","产品研发时间线与里程碑"),
    ("CrossDocAnalysis","跨文档分析","多文档对比分析发现"),
]:
    g.add("kg:"+cls, [("a","owl:Class"),("rdfs:label",lit(lbl)),("rdfs:comment",lit(desc))])

# === ONTOLOGY: Properties ===
for prop, lbl, desc, pt in [
    ("provenance","来源文档","标注实体出现在哪些源文档中","DatatypeProperty"),
    ("priorityLevel","优先级","产品推荐优先级","DatatypeProperty"),
    ("baseValue","基期数值","市场指标基期年份数值","DatatypeProperty"),
    ("forecastValue","预测数值","市场指标预测年份数值","DatatypeProperty"),
    ("baseYear","基期年份","数据起始年份","DatatypeProperty"),
    ("forecastYear","预测年份","数据截止年份","DatatypeProperty"),
    ("cagrValue","CAGR","复合年增长率(数值)","DatatypeProperty"),
    ("metricType","指标类型","marketSize/deviceCount/penetrationRate","DatatypeProperty"),
    ("metricScope","统计口径","市场数据统计边界","DatatypeProperty"),
    ("metricRegion","地理范围","指标覆盖的地理区域","DatatypeProperty"),
    ("metricUnit","数值单位","亿美元/万台/百分比","DatatypeProperty"),
    ("relaySupport","Relay支持","芯片Relay功能支持","DatatypeProperty"),
    ("chipGeneration","芯片代数","Gen2/Gen3/Gen4","DatatypeProperty"),
    ("referenceCount","引用数量","文档参考文献数量","DatatypeProperty"),
    ("fileType","文件类型","markdown/html","DatatypeProperty"),
    ("firstPriority","第一优先方向","文档第一优先产品方向","DatatypeProperty"),
    ("focusCompany","归属公司","文档面向公司","DatatypeProperty"),
    ("metricScope","统计口径","市场数据统计边界","DatatypeProperty"),
    ("maturityLevel","成熟度","市场/技术成熟阶段","DatatypeProperty"),
    ("frequencyBand","频段","区域无线电频段","DatatypeProperty"),
    ("companyType","公司类型","产业链角色","DatatypeProperty"),
    ("sourceType","来源类型","数据来源分类","DatatypeProperty"),
    ("keyFinding","核心发现","数据来源关键结论","DatatypeProperty"),
    ("analysisType","分析类型","矛盾/共识/互补/分歧","DatatypeProperty"),
    ("finding","发现","跨文档分析发现","DatatypeProperty"),
    ("insight","洞察","跨文档分析洞察","DatatypeProperty"),
    ("keyFeatures","核心特性","芯片关键特性","DatatypeProperty"),
    ("networkOperators","网络运营商","区域主要运营商","DatatypeProperty"),
    ("keyDrivers","驱动因素","区域市场核心驱动力","DatatypeProperty"),
    ("issuingBody","发布机构","标准发布方","DatatypeProperty"),
    ("filename","文件名","源文档文件名","DatatypeProperty"),
    ("recommendsProduct","推荐产品","文档推荐产品方向","ObjectProperty"),
    ("identifiesMarket","识别市场","文档识别市场品类","ObjectProperty"),
    ("describesTech","描述技术","文档描述技术方案","ObjectProperty"),
    ("citesSource","引用来源","文档引用数据来源","ObjectProperty"),
    ("targetsRegion","目标区域","产品面向区域","ObjectProperty"),
    ("targetsMarketSegment","目标品类","产品面向品类","ObjectProperty"),
    ("solvesProblem","解决问题","技术解决痛点","ObjectProperty"),
    ("supportedByChip","支持芯片","技术依赖芯片","ObjectProperty"),
    ("definedByStandard","基于标准","技术基于标准","ObjectProperty"),
    ("aboutMarket","关于市场","指标关于品类","ObjectProperty"),
    ("appliesToRegion","适用区域","指标覆盖的地理区域","ObjectProperty"),
    ("measuredBy","数据来源","指标来源","ObjectProperty"),
    ("comparesDocs","对比文档","分析涉及文档","ObjectProperty"),
    ("hasPlan","含路线","文档含实施路线","ObjectProperty"),
    ("manufacturedBy","制造方","芯片制造公司","ObjectProperty"),
    ("requiresTech","依赖技术","产品方向需要的技术方案","ObjectProperty"),
]:
    g.add("kg:"+prop, [("a","owl:"+pt),("rdfs:label",lit(lbl)),("rdfs:comment",lit(desc))])

print("Ontology defined, generating entities...")

# === ENTITIES: Source Documents ===
docs = {
    "doc1": ("市场扫描与技术攻关","2026-08-06-LoRaWAN产品研发计划-市场扫描与技术攻关.md","markdown",28,"精炼结构化; 6大品类+3大区域+Relay/TS011","智能水表+漏损(P0)","通用","$52亿->$1633亿 41.1% CAGR(FMI)"),
    "doc2": ("研发计划汇报(简版)","lorawan-product-rd-plan.md","markdown",10,"简洁汇报; 含中国LoRaWAN竞争格局","智能表计(优先级最高)","HKT","$52亿->$1633亿 41.1% CAGR(FMI)"),
    "doc3": ("汇报材料(多源交叉验证)","LoRaWAN产品研发计划汇报材料.md","markdown",71,"技术最严谨; 多源数据交叉验证","IAQ环境传感器(第一优先)","HKT","多源: SNS 41.2%, Fortune 33.3%, Market.us 32.6%"),
    "doc4": ("汇报材料(最详尽)","基于LoRaWAN技术的产品研发计划汇报材料.md","markdown",120,"最详尽105KB; 部分AI生成; 4类数据优化方案","资产追踪(第一优先级)","通用","$28.5亿->$69.2亿 13.5% CAGR(PW Consulting终端细分)"),
    "doc5": ("HTML可视化报告","lorawan-market-tech-report.html","html",10,"可视化HTML; 引用华宽通PRD; 含通信状态机","IAQ传感器(综合4.6分)","华宽通","$58.6亿->$139.8亿 10.14% CAGR(弈赫咨询)"),
}
for did,(lbl,fn,ft,refs,desc,first,co,mkt) in docs.items():
    g.add("kg:"+did,[
        ("a","kg:SourceDocument"),("rdfs:label",lit(lbl)),("kg:filename",lit(fn)),
        ("kg:fileType",lit(ft)),("kg:referenceCount",f'"{refs}"^^xsd:integer'),
        ("dct:description",lit(desc)),("kg:firstPriority",lit(first)),
        ("kg:focusCompany",lit(co)),("kg:marketSizeValue",lit(mkt)),
        ("dct:created",'"2026-08-06"^^xsd:date'),
    ])

# === ENTITIES: Market Segments ===
segs = {
    "smart_water":("智能水表/漏损检测","成熟/高速增长","doc1,doc2,doc3,doc4,doc5"),
    "smart_gas":("智能气表","高速增长期","doc2,doc3,doc4"),
    "asset_tracking":("资产与人追踪","高速增长期","doc1,doc2,doc3,doc4,doc5"),
    "livestock":("智慧畜牧","早期增长","doc1"),
    "smart_building":("智慧建筑(温湿度/IAQ/烟雾)","成长加速期","doc1,doc2,doc3,doc4,doc5"),
    "smart_parking":("智慧停车","成熟期","doc1,doc2,doc5"),
    "precision_agri":("精准农业(土壤/灌溉)","快速增长","doc1,doc2,doc5"),
    "cold_chain":("冷链监测","成长期","doc3,doc4,doc5"),
    "env_monitoring":("广域环境监测","快速增长","doc3,doc4,doc5"),
    "smart_city":("智慧城市(路灯/垃圾/井盖)","增长期","doc2,doc4,doc5"),
    "energy_mgmt":("能源管理","快速增长","doc5"),
    "industrial_iot":("工业IoT(预测性维护)","增长期","doc2,doc5"),
    "global":("全球整体市场","规模化增长期","doc1,doc2,doc3,doc4,doc5"),
}
for slug,(name,mat,prov) in segs.items():
    g.add("kg:seg_"+slug,[("a","kg:MarketSegment"),("rdfs:label",lit(name)),("kg:maturityLevel",lit(mat)),("kg:provenance",lit(prov))])

# === ENTITIES: Regions ===
regs = {
    "europe":("欧洲","868MHz","KPN/Swisscom/Orange/TTN","欧盟绿色协议/EPBD/水危机","doc1,doc2,doc3,doc4,doc5"),
    "north_america":("北美","915MHz","Helium/Senet/Actility","工业IoT/公用事业/教室CO2法规","doc1,doc2,doc3,doc4,doc5"),
    "latin_america":("拉美","915MHz","American Tower/Everynet","畜牧/农业/智慧城市","doc1,doc2,doc3,doc5"),
    "middle_east":("中东","868/915MHz","STC/Etisalat","Vision 2030/智慧城市项目","doc1,doc2,doc3,doc4,doc5"),
    "china":("中国","470MHz(CN470)","中国LoRa产业生态","智能城市/农业/工业IoT","doc2"),
    "global":("全球","多频段","148运营商/99国","ITU-T LPWAN国际标准","doc1,doc3"),
}
for slug,(name,freq,ops,drivers,prov) in regs.items():
    g.add("kg:reg_"+slug,[("a","kg:Region"),("rdfs:label",lit(name)),("kg:frequencyBand",lit(freq)),("kg:networkOperators",lit(ops)),("kg:keyDrivers",lit(drivers)),("kg:provenance",lit(prov))])

# === ENTITIES: Tech Problems ===
probs = {
    "disconnection":("网络掉线/稳定性不足","设备失联/数据断档/无法远程管控","doc1,doc2,doc3,doc4,doc5"),
    "data_insufficient":("数据上传信息量不足","单帧51-242字节/占空比1%/业务洞察不足","doc1,doc2,doc3,doc4,doc5"),
    "coverage_blind":("覆盖盲区","地下室/金属结构/远距离超覆盖","doc1,doc2,doc3,doc4,doc5"),
}
for slug,(name,detail,prov) in probs.items():
    g.add("kg:prob_"+slug,[("a","kg:TechProblem"),("rdfs:label",lit(name)),("dct:description",lit(detail)),("kg:provenance",lit(prov))])

# === ENTITIES: Technologies ===
prob_map = {"网络稳定性":"kg:prob_disconnection","数据量不足":"kg:prob_data_insufficient","覆盖盲区":"kg:prob_coverage_blind"}
techs = {
    "adr":("ADR自适应数据速率","网络稳定性","动态调整SF/TP; 实测丢包率3.8%->0.6%功耗降36%","成熟","doc1,doc2,doc3,doc4,doc5"),
    "relay_ts011":("LoRaWAN Relay (TS011-1.0.1)","覆盖盲区","电池中继; WOR协议; SX126X/LR11XX支持","成熟(LBM v4)","doc1,doc2,doc3,doc4,doc5"),
    "delta_encoding":("Delta编码","数据量不足","仅传差值; 缓变数据压缩50-70%","成熟","doc1,doc3,doc4,doc5"),
    "binary_encoding":("二进制打包编码","数据量不足","JSON 40-60B->二进制6-10B缩减80-90%","成熟","doc1,doc2,doc3,doc4,doc5"),
    "cayenne_lpp":("Cayenne LPP","数据量不足","标准二进制; TTN/ChirpStack自动解析","成熟","doc3"),
    "lzw_compression":("LZW轻量压缩","数据量不足","MCU端可行; 能耗省约7%","成熟","doc3"),
    "edge_computing":("边缘计算预处理","数据量不足","阈值/异常检测/聚合; 减少80-95%上行","成熟","doc1,doc3,doc4,doc5"),
    "tinyml":("TinyML边缘推理","数据量不足","MCU端NN<12KB; 语义压缩92:1","新兴","doc1,doc4"),
    "store_forward":("Store-and-Forward缓存","数据量不足","RAM+Flash双缓冲; 断网零丢失","成熟","doc1,doc2,doc3,doc4,doc5"),
    "multi_param_fusion":("多参数融合编码","数据量不足","多传感器同帧打包6参数=9字节","成熟","doc1,doc2,doc3,doc4"),
    "fuota":("FUOTA远程固件升级","网络稳定性","ALCSync+FDBT+RMSP+FMP","成熟","doc1,doc4"),
    "watchdog":("硬件看门狗+自愈","网络稳定性","30s超时重启; 分级自愈","成熟","doc1,doc3,doc4,doc5"),
    "comm_state_machine":("通信状态机(doc5独创)","网络稳定性","IDLE->SENDING->WAIT_ACK->RETRY->KEEPALIVE->REJOIN; 指数退避","doc5独创","doc5"),
    "confirmed_uplink":("选择性确认上行","网络稳定性","仅关键帧confirmed; 避免ACK风暴","成熟","doc1,doc3"),
    "link_check":("LinkCheck链路检测","网络稳定性","低频LinkCheckReq; 功耗代价小","成熟","doc1,doc3"),
    "multi_gateway":("多网关冗余覆盖","覆盖盲区","2+网关; UPS+备用4G","成熟","doc1,doc3,doc4"),
    "class_c":("Class C持续监听","网络稳定性","实时确认/配置下发; 功耗增","成熟","doc2,doc4"),
    "flrc_lr2021":("FLRC高速通信(LR2021)","数据量不足","LR2021 Gen4; 2.6Mbps 52倍提升","新一代","doc1"),
    "zml_chunklora":("自适应分包(ZML-ChunkLoRa)","数据量不足","动态分包; 提升30%成功率","新兴","doc4"),
    "satellite_ntn":("卫星LoRa(NTN)","覆盖盲区","偏远区全球覆盖; 延迟高成本高","新兴","doc2,doc3"),
}
for slug,(name,solves,desc,mat,prov) in techs.items():
    g.add("kg:tech_"+slug,[("a","kg:Technology"),("rdfs:label",lit(name)),("dct:description",lit(desc)),("kg:maturityLevel",lit(mat)),("kg:solvesProblem",prob_map.get(solves,"kg:prob_data_insufficient")),("kg:provenance",lit(prov))])

# === ENTITIES: Chips ===
chips_data = {
    "sx1262":("SX1262","Gen2","sub-GHz(150-960MHz)","Relay Tx+Rx","成熟/低成本/DC-DC","doc1,doc2,doc3,doc4"),
    "sx1261":("SX1261","Gen2","sub-GHz","Relay Tx+Rx","低功率版SX1262","doc1,doc3"),
    "sx1268":("SX1268","Gen2","410-810MHz","Relay Tx+Rx","适合中国CN470","doc2,doc3"),
    "llcc68":("LLCC68","Gen2","sub-GHz(150-960MHz)","Relay Tx+Rx","低成本","doc2,doc3"),
    "lr1110":("LR1110","Gen3","sub-GHz","Relay Tx+Rx","集成GNSS+Wi-Fi扫描","doc1,doc3"),
    "lr1120":("LR1120","Gen3","sub-GHz+2.4GHz+卫星","Relay Tx+Rx","多频段; 跨境物流","doc3,doc4"),
    "lr1121":("LR1121","Gen3","sub-GHz+2.4GHz+卫星","Relay Tx+Rx","全球统一BOM","doc2,doc3"),
    "lr2021":("LR2021","Gen4","sub-GHz+2.4GHz","待确认","FLRC 2.6Mbps LoRa Plus","doc1"),
    "sx127x":("SX127x","Gen1","sub-GHz","不支持Relay端","CAD不足; 可做被中继终端","doc3"),
    # --- Modules ---
    "rak4631":("RAK4631","模组","sub-GHz","不支持Relay端","nRF52840+SX1262; 开发评估; RUI3暂不支持TS011","doc2,doc3"),
    "asr6601":("ASR6601","SoC模组","470-960MHz","不支持Relay端","ASR集成MCU+射频; 国产低成本; 可搭Relay组网","doc4"),
    "stm32wl":("STM32WL55/Ex","SoC","sub-GHz","Relay Tx+Rx(预认证)","ST MCU+LBM集成; 通过EU868/IN865/US915预认证测试","doc3,doc4"),
    "lierda_lrnwb25":("利尔达 L-LRNWB25","模组","sub-GHz","Relay Tx+Rx","LoRa Alliance认证; 基于SX126X; 可支持TS011","doc4"),
    "ebyte_e77":("Ebyte E77-900M22S","模组","868-930MHz","待确认","小尺寸抗干扰; OEM/ODM; 868/915双频","doc4"),
    "murata_2pt":("Murata Type 2PT","模组","sub-GHz+卫星L/S","不支持Relay","卫星LoRaWAN模组; 无地面网时通过卫星上传","doc4"),
}
# Module manufacturer mapping
chip_mfr_map = {
    "rak4631":"kg:co_rak", "asr6601":"kg:co_asr", "stm32wl":"kg:co_st_micro",
    "lierda_lrnwb25":"kg:co_lierda", "ebyte_e77":"kg:co_ebyte", "murata_2pt":"kg:co_murata",
}
for slug,(name,gen,freq,relay,feat,prov) in chips_data.items():
    mfr = chip_mfr_map.get(slug, "kg:co_semtech")
    g.add("kg:chip_"+slug,[("a","kg:ChipOrModule"),("rdfs:label",lit(name)),("kg:manufacturedBy",mfr),("kg:chipGeneration",lit(gen)),("kg:frequencyBand",lit(freq)),("kg:relaySupport",lit(relay)),("kg:keyFeatures",lit(feat)),("kg:provenance",lit(prov))])

print("Core entities done, generating standards/companies/sources...")

# === ENTITIES: Standards ===
stds = {
    "ts011_101":("TS011-1.0.1","LoRa Alliance","Relay规范; 2024年9月; 首个全面可互操作版本"),
    "ts011_100":("TS011-1.0.0","LoRa Alliance","Relay初版2022; MAC命令一致性不足"),
    "ts001_l2_104":("TS001 LoRaWAN L2 1.0.4","LoRa Alliance","链路层规范; Relay终端需基于此"),
    "rp2_103":("RP2-1.0.3/1.0.4","LoRa Alliance","区域参数规范"),
    "en14604":("EN14604","CEN","欧洲烟雾报警器标准"),
    "epbd":("EPBD能源效率指令","欧盟","建筑能效; 驱动计量/IAQ需求"),
    "en16798":("EN 16798","CEN","室内环境标准; IAQ政策驱动"),
    "dlms_cosem":("DLMS/COSEM","IEC","公用事业计量协议; 中东强制"),
    "itu_t":("ITU-T LPWAN国际标准","ITU-T","LoRaWAN被认可为LPWAN国际标准"),
    "ddadue":("DDADUE 2025","法国","数字消防法规; 驱动LoRaWAN烟雾探测"),
    "geg":("GEG","德国","德国建筑能效法规"),
    "en54":("EN54","CEN","欧洲消防系统标准"),
    "leed_v5":("LEED v5","USGBC","绿色建筑认证; 加强IAQ要求"),
    "well_v3":("WELL v3","IWBI","健康建筑认证; 含IAQ"),
    "cap_2023":("CAP 2023-2027","欧盟","共同农业政策; 鼓励数字农业"),
    "fsma":("FSMA/食品安全法规","FDA","冷链温度监控法规"),
}
for slug,(name,issuer,desc) in stds.items():
    g.add("kg:std_"+slug,[("a","kg:Standard"),("rdfs:label",lit(name)),("kg:issuingBody",lit(issuer)),("dct:description",lit(desc))])

# === ENTITIES: Companies ===
cos = {
    "semtech":("Semtech","芯片供应商","LoRa核心专利; SX126X/LR11XX/LR2021+LBM协议栈"),
    "lora_alliance":("LoRa Alliance","标准组织","TS011 Relay规范; 认证体系; 2025年报"),
    "milesight":("Milesight (深圳)","竞争对手-高端智能建筑IoT","IAQ传感器/网关/AI摄像头/能耗"),
    "dragino":("Dragino (深圳)","竞争对手-OEM平台","LoRa模组/终端/网关/农业传感器"),
    "rakwireless":("RAKwireless (深圳)","竞争对手-模组+开发者工具","LoRa模组/网关/评估套件"),
    "sensecap":("SenseCAP (Seeed)","竞争对手-垂直行业方案","农业/环境/智慧城市传感器"),
    "abeeway":("Abeeway (Actility)","Relay整机厂商","全球首个商用TS011 Relay; IP68/ATEX"),
    "kroonos":("Kroonos","Relay整机厂商","商用Relay评估套件EUR180"),
    "netmore":("Netmore","网络运营商","瑞典/葡萄牙部署42900传感器+3500网关"),
    "global_omnium":("Global Omnium","水务方案商","Valencia 6万水表+44网关; 97-98%读取率"),
    "iotsens":("IoTsens","传感器方案商","20万+设备; 多场景网络复用"),
    "chipsafer":("Chipsafer (乌拉圭)","畜牧方案商","Semtech合作; LoRa牛群云端监控"),
    "maxtrack":("Maxtrack (巴西)","追踪方案商","LoRa车辆/货物追踪; 扩展畜牧"),
    "tektelic":("TEKTELIC","网关+终端厂商","KONA Micro网关+asset tracker"),
    "kerlink":("Kerlink","网关厂商","iFemtocell网关; 边缘计算"),
    "st_micro":("ST Microelectronics","MCU厂商","STM32CubeWL集成LBM; Relay预认证"),
    "actility":("Actility","网络服务器厂商","ThingPark平台; Abeeway母公司"),
    "italgas":("Italgas (意大利)","公用事业","Nimbus气表NB-IoT+LoRaWAN; 700万用户"),
    "diehl":("Diehl Metering","计量方案商","GCC超180万超声波水表; 沙特本地化"),
    "rak":("RAKwireless","模组厂商","RAK4631=nRF52840+SX1262; RUI3固件"),
    "asr":("ASR Microelectronics","芯片厂商","ASR6601 LoRa SoC(集成MCU+射频)"),
    "lierda":("利尔达科技","模组厂商","L-LRNWB25 LoRa Alliance认证模组"),
    "ebyte":("成都亿佰特(Ebyte)","模组厂商","E77-900M22S 868-930MHz模组"),
    "murata":("Murata(村田)","模组厂商","Type 2PT卫星LoRaWAN模组"),
}
for slug,(name,ctype,desc) in cos.items():
    g.add("kg:co_"+slug,[("a","kg:Company"),("rdfs:label",lit(name)),("kg:companyType",lit(ctype)),("dct:description",lit(desc))])

# === ENTITIES: Data Sources ===
srcs = {
    "fmi":("Future Market Insights","市场研究","$52亿->$1633亿 41.1% CAGR"),
    "gmi":("GMI Insights","市场研究","$37亿->$758亿; 表计占21.7%"),
    "sns":("SNS Insider","市场研究","$52亿->$1641亿 41.2% CAGR"),
    "fortune_bi":("Fortune Business Insights","市场研究","$108.8亿->$1447亿 33.3%"),
    "lora_report":("LoRa Alliance 2025年报","行业联盟","1.25亿设备/625+认证/360成员"),
    "pw_consulting":("PW Consulting","市场研究","$28.5亿->$69.2亿 13.5%(终端细分)"),
    "yihe":("弈赫市场咨询","市场研究","$58.6亿->$139.8亿 10.14%"),
    "market_us":("Market.us","市场研究","$74亿->$1244亿 32.6%"),
    "mam":("MarketsandMarkets","市场研究","$80亿->$327亿 32.4%"),
    "dataintelo":("Dataintelo","市场研究","畜牧$12.3亿->$48.5亿"),
    "qyresearch":("恒州诚思(QYResearch)","市场研究","LoRaWAN传感器市场"),
    "kbv":("KBV Research","市场研究","欧洲CAGR 36.5%"),
    "semtech_blog":("Semtech Blog","厂商","125M里程碑/水危机/拉美/LBM/LR2021"),
    "semtech_wp":("Semtech白皮书","厂商白皮书","LBM Relay: Low-Cost Battery Extender"),
    "jisa":("JISA 2023","学术论文","LoRa数据压缩Performance/Energy(DOI:10.5753)"),
    "acm_csur":("ACM CSur 2025","学术论文","LoRaWAN数据驱动方案综述(Maurya)"),
    "wiley_itl":("Wiley ITL 2025","学术论文","大规模ACK优化(3000节点)"),
    "mdpi_sensors":("MDPI Sensors 2026","学术论文","数据压缩LZW/Huffman/CMIX对比"),
    "spherical":("Spherical Insights","市场研究","IoT资产追踪$50.2亿->$135.6亿"),
    "grand_view":("Grand View Research","市场研究","畜牧监测$57亿->$148亿"),
}
for slug,(name,stype,finding) in srcs.items():
    g.add("kg:src_"+slug,[("a","kg:DataSource"),("rdfs:label",lit(name)),("kg:sourceType",lit(stype)),("kg:keyFinding",lit(finding))])

# === ENTITIES: Product Recommendations ===
prods = {
    "p0_water":("P0-智能水表+漏损","P0","doc1","欧洲水危机+PERTE+98%读取率","seg_smart_water","reg_europe"),
    "p0_asset":("P0-资产追踪器(GPS+温度)","P0","doc1","12.2% CAGR+LR1110单芯片","seg_asset_tracking","reg_global"),
    "p1_livestock":("P1-畜牧追踪+瘤胃胶囊","P1","doc1","12.8% CAGR+南美标杆","seg_livestock","reg_latin_america"),
    "p1_building":("P1-智慧建筑传感器套件","P1","doc1","EPBD/DDADUE/GEG法规","seg_smart_building","reg_europe"),
    "p2_agri":("P2-精准农业","P2","doc1","水资源紧缺+可持续农业","seg_precision_agri","reg_europe"),
    "p2_smoke":("P2-LoRaWAN烟雾报警器","P2","doc1","EN14604+8.2% CAGR","seg_smart_building","reg_europe"),
    "parking":("维持-地磁停车传感器","维持","doc1","已有P0产品; 持续迭代","seg_smart_parking","reg_europe"),
    "first_meter":("第一-智能表计(水/气)","第一","doc2","占LoRaWAN 21.7%最大份额","seg_smart_water","reg_europe"),
    "first_iaq_d3":("第一-IAQ环境传感器","第一","doc3","能力匹配最强+EN16798+14.7%","seg_smart_building","reg_europe"),
    "second_meter_mod":("第二-表计数据采集模组","第二","doc3","水表AMI 28.9% CAGR至1700万","seg_smart_water","reg_europe"),
    "third_coldchain":("第三-资产追踪/冷链","第三","doc3","资产追踪21-35%+冷链ESG","seg_asset_tracking","reg_global"),
    "first_asset_d4":("第一-资产追踪终端","第一","doc4","18.5% CAGR+门槛可控","seg_asset_tracking","reg_global"),
    "second_env_d4":("第二-广域环境监测","第二","doc4","技术重叠+资源复用","seg_env_monitoring","reg_europe"),
    "first_iaq_d5":("第一-IAQ传感器(4.6分)","第一","doc5","五维评估: 匹配5/增长4/复用5","seg_smart_building","reg_europe"),
    "mid_metering":("中期-智能表计","中期","doc5","体量最大; 需MID认证","seg_smart_water","reg_europe"),
    "mid_coldchain":("中期-冷链记录仪","中期","doc5","门槛低; 与IAQ共享技术","seg_cold_chain","reg_global"),
}
for slug,(name,prio,docref,rationale,seg,reg) in prods.items():
    g.add("kg:prod_"+slug,[("a","kg:ProductRecommendation"),("rdfs:label",lit(name)),("kg:priorityLevel",lit(prio)),("dct:description",lit(rationale)),("kg:targetsMarketSegment","kg:"+seg),("kg:targetsRegion","kg:"+reg)])

# === RELATIONSHIPS: Product -> Technology (by market segment tech requirements) ===
seg_tech_map = {
    "smart_water": ["relay_ts011","adr","binary_encoding","delta_encoding","store_forward","multi_param_fusion","fuota","watchdog"],
    "smart_gas": ["relay_ts011","adr","binary_encoding","store_forward","fuota","watchdog"],
    "asset_tracking": ["adr","confirmed_uplink","link_check","binary_encoding","edge_computing","store_forward"],
    "livestock": ["relay_ts011","satellite_ntn","adr","store_forward","binary_encoding"],
    "smart_building": ["relay_ts011","multi_param_fusion","binary_encoding","cayenne_lpp","edge_computing","adr","store_forward"],
    "smart_parking": ["adr","watchdog","comm_state_machine","relay_ts011","confirmed_uplink"],
    "precision_agri": ["relay_ts011","multi_gateway","multi_param_fusion","edge_computing","store_forward"],
    "cold_chain": ["store_forward","binary_encoding","edge_computing","relay_ts011","multi_param_fusion"],
    "env_monitoring": ["multi_param_fusion","binary_encoding","edge_computing","delta_encoding","relay_ts011"],
    "smart_city": ["relay_ts011","adr","multi_gateway","store_forward"],
    "industrial_iot": ["adr","edge_computing","store_forward","relay_ts011"],
    "energy_mgmt": ["adr","binary_encoding","multi_param_fusion","relay_ts011"],
}
for slug,(name,prio,docref,rationale,seg,reg) in prods.items():
    seg_key = seg.replace("seg_","")
    for tech_slug in seg_tech_map.get(seg_key, []):
        g.add("kg:prod_"+slug,[("kg:requiresTech","kg:tech_"+tech_slug)])

# === ENTITIES: Implementation Plans ===
plans = {
    "doc1":("doc1集成路径","评估SWL2001(1-2月)->集成Relay(3-4月)->独立Relay产品(4-6月)->NS Relay支持"),
    "doc3":("doc3四层框架","L1射频:SX1262/LR1120+Relay->L2链路:ADR+断链检测->L3数据:二进制+Delta+LZW+S-F->L4应用:事件化+融合"),
    "doc4":("doc4两步走","第一阶段:资产追踪(成熟方案)->第二阶段:环境监测(复用平台)"),
    "doc5":("doc5三阶段","Phase1(2026Q4-27Q1):IAQ V3量产+CE->Phase2(27Q2-Q3):FCC+北美+冷链原型->Phase3(27Q4-28):表计评估+平台标准化"),
}
for docref,(name,phases) in plans.items():
    g.add("kg:plan_"+docref,[("a","kg:ImplementationPlan"),("rdfs:label",lit(name)),("dct:description",lit(phases))])

# === ENTITIES: Cross-Document Analysis ===
analyses = {
    "market_size":("市场规模数据口径矛盾","5份文档5种口径: FMI $52B->$1633B(41.1%), SNS $52B->$1641B(41.2%), Fortune $108.8B->$1447B(33.3%), PW $28.5B->$69.2B(13.5%终端细分), 弈赫 $58.6B->$139.8B(10.14%)","口径差异根源: LoRaWAN整体 vs LoRa终端细分 vs LoRa传感器细分。FMI/SNS/Fortune最宽泛(硬件+平台+服务), PW最窄(仅终端), 弈赫居中","contradiction"),
    "first_priority":("第一优先产品方向分歧","doc1/2推荐智能水表(规模优先), doc3/5推荐IAQ(匹配优先), doc4推荐资产追踪(增长优先)","分歧根源: 评估权重不同。水表为中期战略(需认证), IAQ为近期可落地(已有基础), 资产追踪为增量方向。三者互补非互斥","contradiction"),
    "tech_consensus":("技术方案高度共识","全部5份文档一致: TS011-1.0.1 Relay + LBM v4(SWL2001) + SX1262/LR11XX","共识基础: LBM是唯一完整开源TS011实现; Abeeway已有商用Relay; STM32CubeWL已预认证","consensus"),
    "data_depth":("数据压缩方案深度差异","doc3/4提供最系统学术依据(JISA/MDPI/ACM论文+LZW/Huffman/CMIX对比); doc5独创统计聚合+趋势编码+事件触发三策略","互补: doc3/4学术严谨 + doc5工程实用 = 完整方案","complement"),
    "competitive":("竞争格局分析覆盖差异","仅doc2系统分析中国LoRaWAN制造商(Milesight/Dragino/RAK/SenseCAP); 其他侧重国际案例","建议: 扩展doc2框架到全部方向+补充国际竞品","divergence"),
    "ref_quality":("引用质量与可信度差异","doc3最规范(71条带URL交叉验证); doc4最多但质量参差(120条含重复; 自注AI生成); 可信度: doc3>doc1>doc5>doc2>doc4","doc4数据需二次验证","divergence"),
    "company_attr":("文档归属公司差异","doc2/3面向HKT; doc5引用华宽通PRD; doc1/4未明确","可能: HKT/华宽通为关联实体; 或不同团队/时期产出","divergence"),
    "state_machine":("通信状态机为doc5独创","doc5唯一提供完整Mermaid状态机(IDLE->SENDING->WAIT_ACK->RETRY->KEEPALIVE->REJOIN->ERROR->SYS_RESET)+四级自愈","工程价值: 可直接转固件; 纳入统一框架标准组件","complement"),
}
for slug,(name,finding,insight,atype) in analyses.items():
    g.add("kg:analysis_"+slug,[("a","kg:CrossDocAnalysis"),("rdfs:label",lit(name)),("kg:finding",lit(finding)),("kg:insight",lit(insight)),("kg:analysisType",lit(atype)),("kg:comparesDocs","kg:doc1"),("kg:comparesDocs","kg:doc2"),("kg:comparesDocs","kg:doc3"),("kg:comparesDocs","kg:doc4"),("kg:comparesDocs","kg:doc5")])

print("All entities done, generating relationships and metrics...")

# === RELATIONSHIPS: Documents -> Entities ===
doc_markets = {
    "doc1":["smart_water","asset_tracking","livestock","smart_building","smart_parking","precision_agri"],
    "doc2":["smart_water","smart_gas","asset_tracking","smart_building","smart_parking","precision_agri","smart_city","industrial_iot"],
    "doc3":["smart_water","smart_gas","asset_tracking","smart_building","env_monitoring","smart_city","precision_agri","cold_chain"],
    "doc4":["smart_water","smart_gas","asset_tracking","env_monitoring","smart_city","precision_agri","cold_chain"],
    "doc5":["smart_water","smart_gas","smart_building","smart_parking","precision_agri","cold_chain","env_monitoring","smart_city","energy_mgmt","industrial_iot"],
}
for doc, segs_list in doc_markets.items():
    for s in segs_list:
        g.add("kg:"+doc,[("kg:identifiesMarket","kg:seg_"+s)])

doc_techs = {
    "doc1":["adr","relay_ts011","delta_encoding","binary_encoding","edge_computing","store_forward","multi_param_fusion","fuota","watchdog","flrc_lr2021","confirmed_uplink","multi_gateway","tinyml"],
    "doc2":["adr","relay_ts011","binary_encoding","edge_computing","store_forward","multi_param_fusion","class_c","multi_gateway","satellite_ntn"],
    "doc3":["adr","relay_ts011","delta_encoding","binary_encoding","cayenne_lpp","lzw_compression","edge_computing","store_forward","multi_param_fusion","watchdog","confirmed_uplink","link_check","multi_gateway","satellite_ntn"],
    "doc4":["adr","relay_ts011","delta_encoding","binary_encoding","edge_computing","store_forward","multi_param_fusion","fuota","watchdog","tinyml","zml_chunklora"],
    "doc5":["adr","relay_ts011","delta_encoding","binary_encoding","edge_computing","store_forward","multi_param_fusion","watchdog","comm_state_machine","multi_gateway"],
}
for doc, techs_list in doc_techs.items():
    for t in techs_list:
        g.add("kg:"+doc,[("kg:describesTech","kg:tech_"+t)])

doc_prods = {
    "doc1":["p0_water","p0_asset","p1_livestock","p1_building","p2_agri","p2_smoke","parking"],
    "doc2":["first_meter"],
    "doc3":["first_iaq_d3","second_meter_mod","third_coldchain"],
    "doc4":["first_asset_d4","second_env_d4"],
    "doc5":["first_iaq_d5","mid_metering","mid_coldchain"],
}
for doc, prods_list in doc_prods.items():
    for p in prods_list:
        g.add("kg:"+doc,[("kg:recommendsProduct","kg:prod_"+p)])

g.add("kg:doc1",[("kg:hasPlan","kg:plan_doc1")])
g.add("kg:doc3",[("kg:hasPlan","kg:plan_doc3")])
g.add("kg:doc4",[("kg:hasPlan","kg:plan_doc4")])
g.add("kg:doc5",[("kg:hasPlan","kg:plan_doc5")])

# === RELATIONSHIPS: Tech -> Chip / Standard ===
# Tech-Standard relations
g.add("kg:tech_relay_ts011",[("kg:definedByStandard","kg:std_ts011_101")])
g.add("kg:tech_adr",[("kg:definedByStandard","kg:std_ts001_l2_104")])

# Tech-Chip/Module relations: Relay (TS011)
for chip in ["sx1262","sx1261","lr1110","lr1120","lr1121"]:
    g.add("kg:tech_relay_ts011",[("kg:supportedByChip","kg:chip_"+chip)])
g.add("kg:tech_relay_ts011",[("kg:supportedByChip","kg:chip_stm32wl")])
g.add("kg:tech_relay_ts011",[("kg:supportedByChip","kg:chip_lierda_lrnwb25")])

# Tech-Chip/Module relations: FLRC (LR2021)
g.add("kg:tech_flrc_lr2021",[("kg:supportedByChip","kg:chip_lr2021")])

# Tech-Chip/Module relations: Satellite NTN
for chip in ["lr1120","lr1121","murata_2pt"]:
    g.add("kg:tech_satellite_ntn",[("kg:supportedByChip","kg:chip_"+chip)])

# Tech-Chip/Module relations: FUOTA (via LBM on Gen2/Gen3 chips)
for chip in ["sx1262","sx1261","sx1268","llcc68","lr1110","lr1120","stm32wl"]:
    g.add("kg:tech_fuota",[("kg:supportedByChip","kg:chip_"+chip)])

# Tech-Chip/Module relations: ADR (all Gen2/Gen3 chips + modules)
for chip in ["sx1262","sx1261","sx1268","llcc68","lr1110","lr1120","lr1121","rak4631","asr6601","stm32wl"]:
    g.add("kg:tech_adr",[("kg:supportedByChip","kg:chip_"+chip)])

# Tech-Chip/Module relations: Watchdog/self-heal (all chips)
for chip in ["sx1262","sx1268","llcc68","lr1110","lr1120","rak4631","stm32wl"]:
    g.add("kg:tech_watchdog",[("kg:supportedByChip","kg:chip_"+chip)])

# Tech-Chip/Module relations: Store-and-Forward (needs Flash, all modules)
for chip in ["sx1262","lr1110","lr1120","rak4631","asr6601","stm32wl"]:
    g.add("kg:tech_store_forward",[("kg:supportedByChip","kg:chip_"+chip)])

# Tech-Chip/Module relations: Edge computing (needs MCU, SoC/modules preferred)
for chip in ["rak4631","asr6601","stm32wl","lierda_lrnwb25","ebyte_e77"]:
    g.add("kg:tech_edge_computing",[("kg:supportedByChip","kg:chip_"+chip)])

# Tech-Chip/Module relations: Confirmed uplink / LinkCheck (all LoRaWAN chips)
for chip in ["sx1262","sx1268","llcc68","lr1110","lr1120","lr1121","rak4631","stm32wl"]:
    g.add("kg:tech_confirmed_uplink",[("kg:supportedByChip","kg:chip_"+chip)])
    g.add("kg:tech_link_check",[("kg:supportedByChip","kg:chip_"+chip)])

# Tech-Chip/Module relations: Multi-gateway (gateway-side, not chip-specific but terminal chips need RX2)
for chip in ["sx1262","lr1110","lr1120","rak4631","stm32wl"]:
    g.add("kg:tech_multi_gateway",[("kg:supportedByChip","kg:chip_"+chip)])

# Tech-Chip/Module relations: Comm state machine (doc5, needs MCU)
for chip in ["sx1262","sx1268","lr1110","rak4631","asr6601","stm32wl"]:
    g.add("kg:tech_comm_state_machine",[("kg:supportedByChip","kg:chip_"+chip)])

# Tech-Chip/Module relations: Binary/Delta/Cayenne encoding (firmware-level, any chip with MCU)
for chip in ["sx1262","sx1268","llcc68","lr1110","rak4631","asr6601","stm32wl"]:
    g.add("kg:tech_binary_encoding",[("kg:supportedByChip","kg:chip_"+chip)])
    g.add("kg:tech_delta_encoding",[("kg:supportedByChip","kg:chip_"+chip)])

# Tech-Chip/Module relations: TinyML (needs sufficient RAM/Flash, SoC/modules only)
for chip in ["rak4631","asr6601","stm32wl"]:
    g.add("kg:tech_tinyml",[("kg:supportedByChip","kg:chip_"+chip)])

# Tech-Chip/Module relations: Multi-param fusion (needs MCU + multi-sensor I/O)
for chip in ["rak4631","asr6601","stm32wl","lierda_lrnwb25"]:
    g.add("kg:tech_multi_param_fusion",[("kg:supportedByChip","kg:chip_"+chip)])

# === RELATIONSHIPS: Doc -> Source ===
doc_src_map = {
    "doc1":["fmi","gmi","kbv","spherical","dataintelo","grand_view","semtech_blog","semtech_wp","jisa","acm_csur","lora_report"],
    "doc2":["fmi","gmi","lora_report","semtech_blog"],
    "doc3":["sns","fortune_bi","market_us","mam","semtech_wp","jisa","mdpi_sensors","acm_csur","wiley_itl"],
    "doc4":["pw_consulting","dataintelo","qyresearch"],
    "doc5":["yihe","lora_report","semtech_blog"],
}
for doc, src_list in doc_src_map.items():
    for s in src_list:
        if g.has("kg:src_"+s):
            g.add("kg:"+doc,[("kg:citesSource","kg:src_"+s)])

# === ENTITIES: Market Metrics (structured: baseValue/forecastValue/cagr split) ===
# Each metric: (slug, label, metricType, metricScope, baseValue, baseYear,
#               forecastValue, forecastYear, cagr, unit, aboutSegment, source, provenance, regionSlug)
metrics = [
    # --- Global LoRaWAN market (multiple sources, scope divergence) ---
    ("m_global_fmi","全球LoRaWAN市场(FMI)","marketSize","LoRaWAN整体(硬件+平台+服务)","52","2025","1633","2035","41.1","亿美元","seg_global","src_fmi","doc1,doc2", "reg_global"),
    ("m_global_sns","全球LoRaWAN市场(SNS)","marketSize","LoRaWAN整体(硬件+平台+服务)","52","2025","1641","2035","41.2","亿美元","seg_global","src_sns","doc3", "reg_global"),
    ("m_global_fortune","LoRa/LoRaWAN IoT市场(Fortune)","marketSize","LoRa/LoRaWAN IoT(含软件+服务)","108.8","2025","1447","2034","33.3","亿美元","seg_global","src_fortune_bi","doc3", "reg_global"),
    ("m_global_yihe","全球LoRaWAN市场(弈赫)","marketSize","LoRaWAN(中等口径)","58.6","2025","139.8","2034","10.14","亿美元","seg_global","src_yihe","doc5", "reg_global"),
    ("m_terminal_pw","全球LoRa终端市场(PW)","marketSize","LoRa终端细分(最窄口径)","28.5","2025","69.2","2032","13.5","亿美元","seg_global","src_pw_consulting","doc4", "reg_global"),
    ("m_market_us","LoRa/LoRaWAN IoT市场(Market.us)","marketSize","LoRa/LoRaWAN IoT(含服务)","74","2023","1244","2033","32.6","亿美元","seg_global","src_market_us","doc3", "reg_global"),
    ("m_mam","LoRa/LoRaWAN IoT市场(MarketsandMarkets)","marketSize","LoRa/LoRaWAN IoT","80","2024","327","2029","32.4","亿美元","seg_global","src_mam","doc3", "reg_global"),
    # --- Device deployment ---
    ("m_devices","全球LoRaWAN连接设备数","deviceCount","LoRa Alliance年报","1.25","2025","","","25","亿台","seg_global","src_lora_report","doc1,doc2,doc3", "reg_global"),
    # --- Smart water meter ---
    ("m_eu_water","欧洲智能水表市场","marketSize","欧洲水表(含多通信技术)","22","2025","","","23.9","亿美元","seg_smart_water","src_gmi","doc1", "reg_europe"),
    ("m_eu_water_ami","欧洲LoRaWAN水表AMI节点","deviceCount","欧洲LoRaWAN水表(仅LoRaWAN)","370","2024","1700","2030","28.9","万节点","seg_smart_water","src_fortune_bi","doc3", "reg_europe"),
    ("m_me_water","中东非智能水表市场","marketSize","中东非水表","-","2025","","","10.35","亿美元","seg_smart_water","src_dataintelo","doc3", "reg_middle_east"),
    # --- Smart gas ---
    ("m_eu_gas","欧洲智能燃气表渗透率","penetrationRate","欧洲气表渗透率","48","2025","62","2031","-","百分比","seg_smart_gas","src_fortune_bi","doc3", "reg_europe"),
    # --- Asset tracking ---
    ("m_global_asset","全球IoT资产追踪市场","marketSize","全球IoT资产追踪(全通信技术)","50.2","2024","135.6","2033","12.2","亿美元","seg_asset_tracking","src_spherical","doc1", "reg_global"),
    ("m_lorawan_asset","LoRaWAN资产追踪市场","marketSize","LoRaWAN资产追踪(仅LoRaWAN)","42","2025","208","2034","21.3","亿美元","seg_asset_tracking","src_dataintelo","doc3", "reg_global"),
    # --- Livestock ---
    ("m_livestock","全球畜牧监测市场","marketSize","全球畜牧监测(全通信技术)","57","2025","148","2033","12.8","亿美元","seg_livestock","src_grand_view","doc1", "reg_global"),
    # --- IAQ / Environment ---
    ("m_eu_iaq","欧洲IAQ监测方案市场","marketSize","欧洲IAQ(含多通信技术)","8.31","2022","13.2","2029","6.9","亿美元","seg_smart_building","src_fortune_bi","doc3", "reg_europe"),
    ("m_lorawan_aq","LoRaWAN空气质量传感器市场","marketSize","LoRaWAN空气传感器(仅LoRaWAN)","-","2025","36","2033","14.7","亿美元","seg_env_monitoring","src_dataintelo","doc3", "reg_global"),
    # --- LoRaWAN sensor (sub-segment) ---
    ("m_sensor_market","全球LoRaWAN传感器市场","marketSize","LoRaWAN传感器细分","2.11","2025","4.75","2032","12.4","亿美元","seg_global","src_yihe","doc5", "reg_global"),
    # --- North America (previously missing) ---
    ("m_na_terminal_pw","北美LoRa终端市场(PW)","marketSize","北美LoRa终端(占比27.7%)","7.89","2025","","","","亿美元","seg_global","src_pw_consulting","doc4", "reg_north_america"),
    ("m_na_lorawan_us","美国LoRaWAN市场","marketSize","美国LoRaWAN(SNS Insider口径)","16","2025","","","","亿美元","seg_global","src_sns","doc3", "reg_north_america"),
    ("m_na_gps_tracker","北美LoRaWAN GPS追踪器","marketSize","北美GPS追踪器(占全球26.71%)","2.10","2025","","","","亿美元","seg_asset_tracking","src_pw_consulting","doc4", "reg_north_america"),
    ("m_na_water_ami","北美+欧洲水表AMI节点合计","deviceCount","北美+欧洲水表AMI(含多通信技术)","-","2030","15450","2030","","万节点","seg_smart_water","src_fortune_bi","doc3", "reg_north_america"),
    ("m_na_iaq","北美IAQ传感器市场","marketSize","北美IAQ(PW Consulting口径)","0.79","2025","","","","亿美元","seg_smart_building","src_pw_consulting","doc4", "reg_north_america"),
    # --- Latin America (previously missing) ---
    ("m_latam_devices","巴西American Tower LoRaWAN设备","deviceCount","巴西(圣保罗/里约/贝洛奥里藏特)","40","2025","","","","万台","seg_smart_city","src_semtech_blog","doc1", "reg_latin_america"),
    ("m_latam_aq","拉美+中东非LoRaWAN空气传感器","marketSize","拉美+中东非合计(占全球16%)","-","2025","1.8","","","亿美元","seg_env_monitoring","src_dataintelo","doc3", "reg_latin_america"),
    # --- Smart city ---
    ("m_saudi_city","沙特智慧城市市场","marketSize","沙特智慧城市","35.5","2025","147.5","2027","-","亿美元","seg_smart_city","src_yihe","doc5", "reg_middle_east"),
]
for slug,label,mtype,scope,bv,by,fv,fy,cagr,unit,seg,src,prov,region in metrics:
    triples = [
        ("a","kg:MarketMetric"),
        ("rdfs:label",lit(label)),
        ("kg:metricType",lit(mtype)),
        ("kg:metricScope",lit(scope)),
        ("kg:metricUnit",lit(unit)),
    ]
    if bv and bv != "-":
        triples.append(("kg:baseValue",lit(bv)))
    if by:
        triples.append(("kg:baseYear",lit(by)))
    if fv and fv != "-":
        triples.append(("kg:forecastValue",lit(fv)))
    if fy:
        triples.append(("kg:forecastYear",lit(fy)))
    if cagr and cagr != "-":
        triples.append(("kg:cagrValue",lit(cagr)))
    triples.append(("kg:appliesToRegion","kg:"+region))
    triples.append(("kg:aboutMarket","kg:"+seg))
    triples.append(("kg:measuredBy","kg:"+src))
    triples.append(("kg:provenance",lit(prov)))
    g.add("kg:metric_"+slug, triples)

# === RENDER ===
out = Path(__file__).parent / "lorawan-kg.ttl"
out.write_text(g.render(), encoding="utf-8")
print(f"Generated: {out}")
print(f"Total blocks: {len(g.blocks)}")
