# 数据库脚本与种子校验说明

本目录包含 MySQL 8.0 数据库配置示例、题库种子离线校验器、单元测试以及本地独立实例的启停与验收脚本。核心建表脚本位于 [V1__baseline.sql](../backend/src/main/resources/db/migration/V1__baseline.sql)。

## 1. 演示种子与离线校验

- [seeds/demo-v1.json](seeds/demo-v1.json)：最小演示题库种子（DS01、DS02 示例题）。
- [seeds/demo-reviews-v1.json](seeds/demo-reviews-v1.json)：对应的独立审校记录示例，按题码、版本号（`revision`）与内容 SHA-256 摘要绑定。
- [validate_seed.py](validate_seed.py)：离线校验题库结构、题型/难度配额、内容摘要及审校状态，并可导出供 Java JDBC 导入器使用的标准批次文件。

运行单元测试与演示种子校验：

```bash
python -m unittest discover -s db
python db/validate_seed.py --seed db/seeds/demo-v1.json --reviews db/seeds/demo-reviews-v1.json
python db/validate_seed.py --seed db/seeds/demo-v1.json --reviews db/seeds/demo-reviews-v1.json --require-approved
```

导出可供 `app.quiz.question.DemoSeedImport` 导入的已校验批次文件：

```bash
python db/validate_seed.py \
  --seed db/seeds/demo-v1.json \
  --reviews db/seeds/demo-reviews-v1.json \
  --export-import db/demo-import.json
```

## 2. 数据库初始化要点

1. 准备 MySQL 8.0.17+ 空库，默认字符集使用 `utf8mb4`，会话时区为 UTC（`+00:00`）。
2. 按顺序执行 [V1__baseline.sql](../backend/src/main/resources/db/migration/V1__baseline.sql) 中的 8 条 `CREATE TABLE` 语句。
3. 建议按最小权限原则为认证（auth）、题库（question）、练习（practice）分别配置数据库账号，并通过环境变量注入连接地址与密码，避免在配置文件中明文保存凭据。
4. 本地独立 MySQL 配置可参考 [course-m1.my.ini.example](course-m1.my.ini.example)。

## 3. 连通性集成测试（可选）

若本机已准备 MySQL 8.0 测试库与只读账号，可在当前终端注入以下环境变量后运行只读连通性测试：

- `QUIZ_DB_URL`：形如 `jdbc:mysql://127.0.0.1:3306/<schema_name>`
- `QUIZ_DB_USER`：只读测试账号
- `QUIZ_DB_PASSWORD`：账号密码（仅注入当前进程）
- `QUIZ_DB_EXPECTED_VERSION`：目标 MySQL 补丁版本，如 `8.0.42`

```bash
mvn -B -ntp -f backend/pom.xml -Dtest=DbConnectivityIT test
```

## 4. 本地独立验收脚本说明

目录中的 `course_m1.py`、`course_m2.py`、`m2_extended.py`、`course_formal.py` 与 `formal_g4_g5.py` 为本地独立 Windows MySQL 实机验收自动化脚本（依赖本地 DPAPI 凭据容器与独立实例路径），保留在仓库中供审阅者参考自动化测试、并发压测与只读对账实现；常规开发及离线回归测试无需运行这些脚本，也无需配置 DPAPI。

