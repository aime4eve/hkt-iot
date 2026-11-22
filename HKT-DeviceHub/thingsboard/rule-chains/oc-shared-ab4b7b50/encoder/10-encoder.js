var CmdCodecEnum = {
    InfraredCountingReportingMode: {
        cmd: 0x04,
        attrName: "infraredCountReportMode",
        byteNum: 1
    },
    PeriodicReportingInterval: {
        cmd: 0x05,
        attrName: "periodicReportInterval",
        byteNum: 2
    },
    InfraredCountingCumulativePeopleNumberThreshold: {
        cmd: 0x06,
        attrName: "infraredCountPeopleNumThreshold",
        byteNum: 2
    },
    InfraredCountingPeopleNumberReport: {
        cmd: 0x07,
        attrName: "infraredCountPeopleNumReport",
        byteNum: 12
    },
    GateMagneticMode: {
        cmd: 0x22,
        attrName: "gateMagneticMode",
        byteNum: 1
    },
    GateMagneticCountingTimePeriod: {
        cmd: 0x23,
        attrName: null,
        byteNum: 4,
        downCmd: function(params) {
            var period = params
                .gateMagneticCountingTimePeriod;
            var split = period.split("~");
            var split1 = split[0].split(":");
            var split2 = split[1].split(":");
            return number2Hex(0x23, 2) +
                int2aByteHex(parseInt(split1[0])) +
                int2aByteHex(parseInt(split1[1])) +
                int2aByteHex(parseInt(split2[0])) +
                int2aByteHex(parseInt(split2[1]));
        }
    },
    GateMagneticCountingInterval: {
        cmd: 0x24,
        attrName: "gateMagneticCountInterval",
        byteNum: 2,
        downCmd: function(params) {
            return number2Hex(0x24, 2) + number2Hex(
                params
                .gateMagneticCountInterval, 4);
        }
    },
    GateMagneticHeartbeatInterval: {
        cmd: 0x25,
        attrName: "gateMagneticHeartbeatInterval",
        byteNum: 1,
        downCmd: function(params) {
            return number2Hex(0x25, 2) + number2Hex(
                params
                .gateMagneticHeartbeatInterval,
                4);
        }
    },
    LedDisplayMode: {
        cmd: 0x29,
        attrName: "ledDisplayMode",
        byteNum: 1
    },
    BuzzerActivationStatus: {
        cmd: 0x2A,
        attrName: "buzzerActiveStatus",
        byteNum: 1
    },
    TemperatureUnitDisplay: {
        cmd: 0x2B,
        attrName: "temperatureUnitDisplay",
        byteNum: 1
    },
    ElectronicPaperDisplayMode: {
        cmd: 0x2C,
        attrName: "electronicPaperDisplayMode",
        byteNum: 1
    },
    FlipDisplayOfElectronicPaper: {
        cmd: 0x2D,
        attrName: "electronicPaperFlipDisplay",
        byteNum: 1
    },
    GasUnitPrice: {
        cmd: 0x33,
        attrName: "gasUnitPrice",
        byteNum: 4,
        downCmd: function(params) {
            return number2Hex(0x33, 2) + number2Hex(
                Math.round(parseFloat(params
                    .gasUnitPrice) * 100), 8);
        }
    },
    GasCharge: {
        cmd: 0x34,
        attrName: "gasBalance",
        byteNum: 4,
        downCmd: function(params) {
            return number2Hex(0x34, 2) + number2Hex(
                Math.round(parseFloat(params
                    .gasBalance) * 100), 8);
        }
    },
    GasUsage: {
        cmd: 0x35,
        attrName: "gasUsage",
        byteNum: 4,
        downCmd: function(params) {
            return number2Hex(0x35, 2) + number2Hex(
                Math.round(parseFloat(params
                    .gasUsage) * 100), 8);
        }
    },
    GasSurplus: {
        cmd: 0x36,
        attrName: "gasSurplus",
        byteNum: 4,
        downCmd: function(params) {
            return number2Hex(0x36, 2) + number2Hex(
                Math.round(parseFloat(params
                    .gasSurplus) * 100), 8);
        }
    },
    GasBalance: {
        cmd: 0x37,
        attrName: "gasBalance",
        byteNum: 4,
        downCmd: function(params) {
            return number2Hex(0x37, 2) + number2Hex(
                Math.round(parseFloat(params
                    .gasBalance) * 100), 8);
        }
    },
    ValveControl: {
        cmd: 0x38,
        attrName: "valveStatus",
        byteNum: 1,
        downCmd: function(params) {
            return number2Hex(0x38, 2) + number2Hex(
                params.valveStatus, 2);
        }
    },
    WorkingModeConfig: {
        cmd: 0x39,
        attrName: null,
        byteNum: 15,
        downCmd: function(params) {
            var workMode = params.workMode;
            if (workMode === 0) {
                var reportInterval = params
                    .fixedReportInterval;
                if (reportInterval < 1 ||
                    reportInterval > 1440) {
                    return null;
                }
                // Fixed-mode frame per firmware (16-byte value): type, runMode,
                // two zeroed 6-byte slot blocks, then idleReportInterval (u16 BE).
                return number2Hex(0x39, 2) +
                    number2Hex(workMode, 2) +
                    "000000000000000000000000" +
                    number2Hex(reportInterval, 4);
            } else if (workMode === 1) {
                var segment1Interval = params
                    .segment1ReportInterval;
                var segment1StartHour = params
                    .segment1StartHour;
                var segment1StartMin = params
                    .segment1StartMin;
                var segment1EndHour = params
                    .segment1EndHour;
                var segment1EndMin = params
                    .segment1EndMin;
                var segment2Interval = params
                    .segment2ReportInterval;
                var segment2StartHour = params
                    .segment2StartHour;
                var segment2StartMin = params
                    .segment2StartMin;
                var segment2EndHour = params
                    .segment2EndHour;
                var segment2EndMin = params
                    .segment2EndMin;
                var idleInterval = params
                    .idleReportInterval;
                if (segment1Interval < 1 ||
                    segment1Interval > 1440 ||
                    segment1StartHour < 0 ||
                    segment1StartHour > 23 ||
                    segment1StartMin < 0 ||
                    segment1StartMin > 59 ||
                    segment1EndHour < 0 ||
                    segment1EndHour > 23 ||
                    segment1EndMin < 0 ||
                    segment1EndMin > 59 ||
                    segment2Interval < 1 ||
                    segment2Interval > 1440 ||
                    segment2StartHour < 0 ||
                    segment2StartHour > 23 ||
                    segment2StartMin < 0 ||
                    segment2StartMin > 59 ||
                    segment2EndHour < 0 ||
                    segment2EndHour > 23 ||
                    segment2EndMin < 0 ||
                    segment2EndMin > 59 ||
                    (idleInterval !== 0 && (
                        idleInterval < 10 ||
                        idleInterval > 1440))) {
                    return null;
                }
                return number2Hex(0x39, 2) +
                    number2Hex(workMode, 2) +
                    number2Hex(segment1Interval,
                    4) +
                    int2aByteHex(
                    segment1StartHour) +
                    int2aByteHex(segment1StartMin) +
                    int2aByteHex(segment1EndHour) +
                    int2aByteHex(segment1EndMin) +
                    number2Hex(segment2Interval,
                    4) +
                    int2aByteHex(
                    segment2StartHour) +
                    int2aByteHex(segment2StartMin) +
                    int2aByteHex(segment2EndHour) +
                    int2aByteHex(segment2EndMin) +
                    number2Hex(idleInterval, 4);
            }
            return null;
        }
    },
    DailyScheduledOperationOfDevice: {
        cmd: 0x7F,
        attrName: null,
        byteNum: 0,
        downCmd: function(params) {
            return number2Hex(0x7F, 2) +
                int2aByteHex(params.event) +
                int2aByteHex(params.hour) +
                int2aByteHex(params.minuter);
        }
    },
    CancelScheduledEvents: {
        cmd: 0x7F,
        attrName: null,
        byteNum: 0,
        downCmd: function() {
            return "7F000000";
        }
    },
    SynchronizeSystemTime: {
        cmd: 0x80,
        attrName: "systemTime",
        byteNum: 0,
        downCmd: function(params) {
            var date = params.systemTime;
            if (typeof date === 'string' ||
                typeof date === 'number') {
                date = new Date(date);
            }
            return number2Hex(0x80, 2) +
                int2aByteHex(date.getFullYear() -
                    2000) +
                int2aByteHex(date.getMonth()) +
                int2aByteHex(date.getDate()) +
                int2aByteHex(date.getHours()) +
                int2aByteHex(date.getMinutes()) +
                int2aByteHex(date.getSeconds());
        }
    },
    RestoreDefaultFactorySettings: {
        cmd: 0x85,
        attrName: "format",
        byteNum: 1
    },
    DataSynchronizationCycle: {
        cmd: 0x86,
        attrName: "dataSyncCycle",
        byteNum: 2,
        downCmd: function(params) {
            return number2Hex(0x86, 2) + number2Hex(
                params.dataSyncCycle, 4);
        }
    },
    HeartbeatIntervalSetting: {
        cmd: 0x87,
        attrName: "heartbeat",
        byteNum: 2,
        downCmd: function(params) {
            return number2Hex(0x87, 2) + number2Hex(
                params.heartbeat, 4);
        }
    },
    RawDownlink: {
        // Pass-through entry: the caller supplies the complete frame (header
        // 68 6B 74 + special + seq + TLVs) and it is forwarded unchanged.
        cmd: null,
        attrName: null,
        byteNum: 0,
        rawDownlink: true,
        downCmd: function(params) {
            var payload = params.payload;
            if (typeof payload !== 'string') {
                return null;
            }
            var hex = payload.replace(/\s/g, '').toUpperCase();
            if (!/^686B74[0-9A-F]{4}([0-9A-F]{2})+$/.test(hex)) {
                return null;
            }
            return hex;
        }
    },
    Ack: {
        cmd: 0xFF,
        attrName: null,
        byteNum: 0,
        downCmd: function() {
            return number2Hex(0xFF, 2);
        }
    }
};

function number2Hex(num, length) {
    var hex = num.toString(16).toUpperCase();
    while (hex.length < length) {
        hex = '0' + hex;
    }
    return hex;
}

function int2aByteHex(value) {
    return number2Hex(value & 0xFF, 2);
}

function downCmd(codec, params) {
    if (codec.downCmd) {
        return codec.downCmd(params);
    }
    var attrValue = params[codec.attrName];
    if (attrValue === undefined || attrValue === null) {
        return null;
    }
    var value = typeof attrValue === 'number' ? attrValue :
        parseInt(attrValue);
    return number2Hex(codec.cmd, 2) + number2Hex(value,
        codec.byteNum * 2);
}

function encode(func) {
    var method = func.method;
    if (!method) {
        return null;
    }

    var cmd = CmdCodecEnum[method];
    if (!cmd) {
        return null;
    }

    var params = func.params;
    if (typeof params === 'string') {
        try {
            params = JSON.parse(params);
        } catch (e) {
            return null;
        }
    }

    var encodeResult = downCmd(cmd, params);
    if (encodeResult === null) {
        return null;
    }

    if (cmd.rawDownlink) {
        return encodeResult;
    }

    return '686B740001' + encodeResult;
}

function toObj(obj) {
    if (obj instanceof Object) {
        return obj;
    }
    obj = JSON.parse(obj);
    if (!obj) {
        return {};
    }
    return obj;
}

if (msg.method) {
    msg.params = toObj(msg.params)
    var func = {
        method: msg.method,
        params: msg.params || {}
    };

    var result = encode(func);
    if (result) {
        msg.cmd = result;
    }
}

return {
    msg: msg,
    metadata: metadata,
    msgType: msgType
};