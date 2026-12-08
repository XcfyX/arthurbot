# ESP 44针与辅助接口

U1开发板元件面朝上，Type-C朝板下方；J20复制L1–L22，J21复制R1–R22。全部44针可访问，不代表44个空闲GPIO。

|物理位|原脚名|网络|使用限制|
|---|---|---|---|
|L1|3V3|ESP_3V3|电源/地，不是GPIO|
|L2|3V3|ESP_3V3|电源/地，不是GPIO|
|L3|EN|ESP_EN|启动/USB/下载/复位特殊，勿任意拉电平|
|L4|GPIO4|RR_ENC_A|电机/编码器已占用，仅监测/协调复用|
|L5|GPIO5|RR_ENC_B|电机/编码器已占用，仅监测/协调复用|
|L6|GPIO6|RR_IN1|电机/编码器已占用，仅监测/协调复用|
|L7|GPIO7|RR_IN2|电机/编码器已占用，仅监测/协调复用|
|L8|GPIO15|RF_ENC_A|电机/编码器已占用，仅监测/协调复用|
|L9|GPIO16|RF_ENC_B|电机/编码器已占用，仅监测/协调复用|
|L10|GPIO17|RF_IN1|电机/编码器已占用，仅监测/协调复用|
|L11|GPIO18|RF_IN2|电机/编码器已占用，仅监测/协调复用|
|L12|GPIO8|I2C_SDA|I2C共享/传感器已占用|
|L13|GPIO3|GPIO3_STRAP|启动/USB/下载/复位特殊，勿任意拉电平|
|L14|GPIO46|GPIO46_STRAP|启动/USB/下载/复位特殊，勿任意拉电平|
|L15|GPIO9|I2C_SCL|I2C共享/传感器已占用|
|L16|GPIO10|LF_IN1|电机/编码器已占用，仅监测/协调复用|
|L17|GPIO11|LF_IN2|电机/编码器已占用，仅监测/协调复用|
|L18|GPIO12|UART_TX|UART扩展|
|L19|GPIO13|UART_RX|UART扩展|
|L20|GPIO14|SERVO1_SIG|舵机预留；拔掉舵机且停用控制后才可GPIO复用|
|L21|5VIN|ESP_5V_IN|电源/地，不是GPIO|
|L22|GND|GND|电源/地，不是GPIO|
|R1|GND|GND|电源/地，不是GPIO|
|R2|TX0|UART0_TX|启动/USB/下载/复位特殊，勿任意拉电平|
|R3|RX0|UART0_RX|启动/USB/下载/复位特殊，勿任意拉电平|
|R4|GPIO1|LR_ENC_A|电机/编码器已占用，仅监测/协调复用|
|R5|GPIO2|LR_ENC_B|电机/编码器已占用，仅监测/协调复用|
|R6|GPIO42|LR_IN2|电机/编码器已占用，仅监测/协调复用|
|R7|GPIO41|LR_IN1|电机/编码器已占用，仅监测/协调复用|
|R8|GPIO40|LF_ENC_B|电机/编码器已占用，仅监测/协调复用|
|R9|GPIO39|LF_ENC_A|电机/编码器已占用，仅监测/协调复用|
|R10|GPIO38|MPU_INT|I2C共享/传感器已占用|
|R11|GPIO37|GPIO37_RSVD|模块存储器保留，不作为普通扩展|
|R12|GPIO36|GPIO36_RSVD|模块存储器保留，不作为普通扩展|
|R13|GPIO35|GPIO35_RSVD|模块存储器保留，不作为普通扩展|
|R14|GPIO0|GPIO0_STRAP|启动/USB/下载/复位特殊，勿任意拉电平|
|R15|GPIO45|GPIO45_STRAP|启动/USB/下载/复位特殊，勿任意拉电平|
|R16|GPIO48|GPIO48_LED|板载LED复用|
|R17|GPIO47|INA_ALERT_N|I2C共享/传感器已占用|
|R18|GPIO21|SERVO2_SIG|舵机预留；拔掉舵机且停用控制后才可GPIO复用|
|R19|GPIO20|GPIO20_USB|启动/USB/下载/复位特殊，勿任意拉电平|
|R20|GPIO19|GPIO19_USB|启动/USB/下载/复位特殊，勿任意拉电平|
|R21|GND|GND|电源/地，不是GPIO|
|R22|GND|GND|电源/地，不是GPIO|

辅助：I2C SDA8/SCL9；UART TX12/RX13；INA ALERT47；MPU INT38；SERVO1 GPIO14、SERVO2 GPIO21。四轮电机10/11、41/42、17/18、6/7与编码器39/40、1/2、15/16、4/5保持当前固件。

GPIO14/21是硬件预留，固件未启用舵机。除GPIO48/特殊脚的受限复用外，此组合没有额外未占用通用GPIO；J24明确为14/21并联监测/复用口。
