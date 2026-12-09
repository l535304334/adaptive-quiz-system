# Python 离线仿真与跨语言数值校验

本目录仅用于**独立离线仿真实验**与**跨语言数值一致性校验**。Java 在线后端不调用本目录代码，也不共享生产凭据或线上用户模型。

## 1. 环境准备

已在 Python 3.13 环境验证，锁定依赖见 [requirements-windows.txt](requirements-windows.txt)（主要包含 `numpy`、`pandas`、`matplotlib`）。

```bash
python -m venv experiments/.venv
# Windows PowerShell 激活后安装依赖
experiments/.venv/Scripts/python -m pip install -r experiments/requirements-windows.txt
```

## 2. 运行离线单元测试

```bash
# 离线仿真与统计单元测试（20 项）
python -m unittest discover -s experiments

# G4 跨语言原始行复算单元测试（12 项）
python -m unittest discover -s experiments/fixtures
```

## 3. 快速 Smoke 仿真复现

使用轻量配置运行四策略（LinUCB / Random / Weakest-first / SM-2-inspired）冒烟测试并生成分析摘要（输出目录默认被 `.gitignore` 忽略）：

```bash
python experiments/run.py --config experiments/config/smoke.json --out experiments/results/smoke
python experiments/analyze.py --input experiments/results/smoke --out experiments/results/smoke-analysis
```

配对重采样小样：

```bash
python experiments/run.py --config experiments/config/smoke-paired.json --out experiments/results/paired-smoke
python experiments/analyze.py \
  --input experiments/results/paired-smoke \
  --out experiments/results/paired-analysis \
  --bootstrap-seed 9010 \
  --bootstrap-resamples 200
```

## 4. C1-G 完整正式仿真复现

正式实验配置已冻结在 [config/main.frozen.json](config/main.frozen.json)（30 个随机种子 × 60 名虚拟学习者 × 100 步，包含主实验四组、单因素敏感性实验与混合反馈实验）。完整运行并生成图表：

```bash
python experiments/formal_run.py --out experiments/results/c1-g-rerun --workers 4
python experiments/formal_analyze.py \
  --input experiments/results/c1-g-rerun \
  --out experiments/results/c1-g-rerun/analysis
```

如运行中途中断，可对同一输出目录附加 `--resume` 断点续跑。主实验与敏感性分析结果图表已归档在 [docs/figures/](../docs/figures/)。

## 5. Java / Python 数值一致性探针

[fixtures/check_c1d.py](fixtures/check_c1d.py) 提供 Python 参考数值计算，并可传入本地 Apache Commons Math `3.6.1` JAR 路径与 [fixtures/C1DProbe.java](fixtures/C1DProbe.java) 做跨语言精度核对：

```bash
python experiments/fixtures/check_c1d.py
python experiments/fixtures/check_c1d.py --commons-math-jar <path/to/commons-math3-3.6.1.jar>
```
