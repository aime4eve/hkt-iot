#!/bin/bash
# 启动物联网硬件设计专用 Agent（iot-hw profile，插件仅在此会话生效）
export PATH="/Users/hkt/.dsh/dsh-runtimes/dsh-primary-runtime/dependencies/node/bin:$PATH"
exec npm exec --yes --package @deepseek-ai/dsh@0.2.2-rc.1 -- dsh --profile iot-hw "$@"
