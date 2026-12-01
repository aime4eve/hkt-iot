# 工单A（台账下发命令 + 操作者留痕）dev 验证 — 2026-12-01 09:50

PASS=10 FAIL=0 BLOCKED=0

| 编号 | 期望 | 实际 | 结论 | 备注 |
|---|---|---|---|---|
| V-A0a | swagger：列表/详情响应 schema 含 operator 字段 | {'CommandDetailResponse': True, 'CommandListItemResponse': True} | PASS |  |
| V-A0b | swagger：create 与 cancel 都声明可选请求头 X-Operator（in=header, required=false） | {'create': [{'name': 'X-Operator', 'in': 'header', 'required': False, 'schema': {'type': 'string'}}], 'cancel': [{'name': 'X-Operator', 'in': 'header', 'required': False, 'schema': {'type': 'string'}} | PASS |  |
| V-A0c | 错误码表不变（契约 §3）：拒绝类错误在携带 X-Operator 时仍返回原 code 与 HTTP 映射 | {'PAYLOAD_INVALID': (422, 'PAYLOAD_INVALID'), 'COMMAND_NOT_SUPPORTED': (422, 'COMMAND_NOT_SUPPORTED'), 'MISSING_PROJECT_HEADER': (400, 'MISSING_PROJECT_HEADER'), 'DEVICE_NOT_FOUND': (404, 'DEVICE_NOT_ | PASS | 另 4 枚见 V-A3.3（503）与 V-A3.7（409）；COMMAND_ALREADY_DELIVERED / DEVICE_NOT_DOWNLINK_CAPABLE 需 SENT 行或无 TB 绑定设备，dev 未触发，由单测覆盖 |
| V-A3.1 | 越权：PARKING 头打 LIVESTOCK 设备 → 与「设备不存在」逐字相同的 404 | {'parking': {'status': 404, 'body': {'error': 'Not Found', 'status': 404, 'code': 'DEVICE_NOT_FOUND', 'message': 'resource not found or not accessible for this project'}}, 'unknownDevice': {'status':  | PASS |  |
| V-A3.2 | 缺 X-Project → 400 MISSING_PROJECT_HEADER | {'status': 400, 'code': 'MISSING_PROJECT_HEADER'} | PASS |  |
| V-A3.3 | 设备 58 失败路径（TB 绑定为不存在的 UUID）：503 COMMAND_QUEUE_UNAVAILABLE + 行 FAILED + 操作者落库 | {'status': 503, 'code': 'COMMAND_QUEUE_UNAVAILABLE', 'rowStatus': 'FAILED', 'operator': 'zcode%E9%AA%8C%E6%94%B6%E7%94%B2', 'failureReason': 'TbHttpException: TB call failed: /api/rpc/oneway/00000000- | PASS |  |
| V-A3.4 | 超长截断到 64；首尾空白与制表符被清理 | {'len': 64, 'head': 'xxxxxx', 'ctrl': 'ops-7f'} | PASS |  |
| V-A3.5 | 未带 X-Operator → 行 operator 为 null（不写空串） | {'hasField': True, 'operator': None} | PASS |  |
| V-A3.6 | 详情回显 operator；跨项目读详情 404；跨项目列表不泄露（200 空列表） | {'detailStatus': 200, 'detailOperator': 'zcode%E9%AA%8C%E6%94%B6%E7%94%B2', 'crossStatus': 404, 'leakTotal': 0} | PASS |  |
| V-A3.7 | cancel 带 X-Operator 打终态行 → 409 COMMAND_TERMINAL；操作者列保持签发人（取消者不落库） | {'cancelStatus': 409, 'code': 'COMMAND_TERMINAL', 'operatorAfter': 'zcode%E9%AA%8C%E6%94%B6%E7%94%B2'} | PASS |  |
