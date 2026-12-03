
/* Includes ------------------------------------------------------------------*/
#include "LoRaWAN_APPLY.h"
#include "LoRaWAN_ATCMD.h"
#include "acc.h"
#include "adc.h"
#include "ble_upgrade.h"
#include "communicate.h"
#include "config.h"
#include "control_center.h"
#include "flash.h"
#include "gpio.h"
#include "gps.h"
#include "iic.h"
#include "lwrb.h"
#include "p25q40.h"
#include "rtc.h"
#include "sht40x.h"
#include "spi.h"
#include "systick.h"
#include "tim.h"
#include "uart.h"

/**
 * @brief  Main program.
 * @param  None
 * @retval None
 */
int main(void)
{
    Systick_Init();
    SystemClock_Config();
    PeriphCommonClock_Config();
    App_PortCfg();
    App_Uart1Cfg();
    App_LpUart1Cfg();
    App_Uart2Cfg();
    App_Uart3Cfg();
    Spi2Init();
    Spi3Init();
    I2C1_Init();
    TIM16_Init(1000, 16);
    __enable_irq();
    IWDG_Init();
    FLASH_Read_Param();
#if NOR_FLASH_ENABLE
    flash_db_init();
#endif
    lwrbDataInit();
    SHT40X_Init();
    
    Acc_Init();
    LoRaWAN_Init();
    ADC_BatterySglConvert();
    Device_SglConvert();
    memset(uartBle.recvData, 0, sizeof(uartBle.recvData));
    memset(uartLoRa.recvData, 0, sizeof(uartLoRa.recvData));
    device_t.sleep_delay = 0;
    
    /* Infinite loop */
    while (1) {
        systemLowPowerMode_Config();
        /* 升级会话期间暂停入网与LoRa数据发送（AT交互/等待空中发射会阻塞主循环，
         * 拖慢蓝牙升级帧的收发）；传感器照常检测，状态标志积压待升级结束后上报 */
        if (!upg_ble_active()) {
            LoRaWAN_JoinInit();
            DeviceStateProcess();
        }
        Gps_Handler();
        Acc_Handler();
        fromUartDataHandle();
        upg_ble_poll();
        LL_IWDG_ReloadCounter(IWDG);
        // lwrbTest();
    }
}

/**
 * @brief  This function is executed in case of error occurrence.
 * @retval None
 */
void Error_Handler(void)
{
    /* USER CODE BEGIN Error_Handler_Debug */
    /* User can add his own implementation to report the HAL error return state */
    __disable_irq();
    while (1) {
    }
    /* USER CODE END Error_Handler_Debug */
}
