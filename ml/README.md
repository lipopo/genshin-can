# Jev 离线训练

从仓库根目录使用 Python 3.10+。正式任务统一经 [Google Colab CLI](https://github.com/googlecolab/google-colab-cli) 提交。准备设备、采集字段、分组、算法选择和发布标准见[完整训练指南](../docs/MODEL_TRAINING.md)。

```bash
colab sessions
python3 ml/colab_job.py --demo policy --dry-run
python3 ml/colab_job.py --demo policy
python3 ml/colab_job.py --demo vision
```

在 WSL 中若使用 ADC，则先执行 `colab --auth adc sessions`，训练命令加 `--auth adc`。具体步骤见[重复登录处理](../docs/MODEL_TRAINING.md#wsl-重复登录)。

`--dry-run` 只检查任务，不连接云端。临时 GPU 默认 T4。复用用户自己的 GPU 会话时加 `--session 已有会话名`，脚本会保留会话。输出下载到 `ml/artifacts/colab/`。每次下载最新断点、最佳参数、TorchScript 和指标。使用 `--resume 断点文件路径 --epochs 目标总轮数` 续训。

| 文件 | 用途 |
|---|---|
| [colab_job.py](colab_job.py) | 只打包训练代码、指定数据和可选的续训文件，提交任务并回收结果 |
| [checkpoint.py](checkpoint.py) | 保存轮次、优化器、目标网络、随机状态和最佳参数，核对数据与配置 |
| [data_validator.py](data_validator.py) | 64 维数据检查、按轨迹切段和生成新文件 |
| [reward_engine.py](reward_engine.py) | 有完整世界信息时对照 Kotlin 奖励分量 |
| [train_jev_v9_temporal.py](train_jev_v9_temporal.py) | 72 维时序策略与 BC、AWR、IQL、采样 CQL 实验 |
| [train_tiny_cnn_v5.py](train_tiny_cnn_v5.py) | 三帧视觉回归、困难样本加权、温度校准 |
| [make_fixture.py](make_fixture.py) | 合成小样本，只用于检查安装和流程 |
| [eval_parity.py](eval_parity.py) | 当前 V8 策略参考向量及 v4 视觉资产信息 |

本地只做回归时，在隔离的 Python 环境执行以下命令。CLI 客户端本身不依赖本地 PyTorch。

```bash
python3 -m pip install -r ml/requirements.txt
python3 -m unittest discover -s ml -v
python3 ml/make_fixture.py --images
python3 ml/data_validator.py ml/artifacts/demo/sample.jsonl
python3 ml/reward_engine.py
python3 ml/eval_parity.py
```

不提交真实轨迹、截图、云端登录材料、断点和候选权重。模型格式与端侧运行时尚未适配，禁止直接替换应用内 JSON。
