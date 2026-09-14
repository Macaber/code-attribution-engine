# Code Attribution Engine — 过滤规则说明文档 (AttributionFilter)

为了避免对非代码文件（如各类包管理锁定文件、第三方依赖库、编译构建产物、测试快照、二进制、日志等）进行无效的相似度归因分析，并防止其庞大的变更行数严重污染出码率的分母，系统在 `WebhookController` 接收 Merge Webhook 时引入了多维前置过滤器 `AttributionFilter`。

该机制在任务入队前将不符合要求的变更文件剔除，能够有效减少 Redis 队列数据体积，降低后台工作线程（Worker）的计算开销；当整个 Merge 请求均无有效代码变更时直接返回 `skipped`，不占用任何计算资源。

---

## ⚙️ 过滤器配置参数 (Configuration)

过滤器所有的规则都可以通过 `src/main/resources/application.properties` 进行定制，核心配置项如下：

| 配置属性 (Properties) | 默认值 | 说明 |
|---|---|---|
| `attribution.filter.enabled` | `true` | 是否全局开启前置过滤器 |
| `attribution.filter.exclude-filenames` | `package-lock.json,pnpm-lock.yaml,yarn.lock,bun.lockb,bun.lock,npm-shrinkwrap.json,go.sum,go.work.sum,Cargo.lock,composer.lock,Podfile.lock,Package.resolved,packages.lock.json,pubspec.lock,Pipfile.lock,poetry.lock,uv.lock,pdm.lock,schema.rb` | 逗号分隔的精确文件名黑名单（大小写不敏感） |
| `attribution.filter.exclude-paths` | `vendor/,node_modules/,Pods/,dist/,build/,target/,out/,bin/,obj/,third_party/,thirdparty/,extern/,__snapshots__/,coverage/,.next/,.nuxt/` | 逗号分隔的目录与路径黑名单（支持前缀与路径段匹配） |
| `attribution.filter.exclude-patterns` | `.*\\.min\\.(js\|css)$,.*\\.pb\\.go$,.*_pb2\\.py$,.*_pb2_grpc\\.py$,.*\\.map$,.*\\.snap$,.*\\.pbxproj$` | 逗号分隔的正则模式黑名单（忽略大小写，匹配完整相对路径） |
| `attribution.filter.exclude-extensions` | `log,txt,png,jpg,jpeg,gif,pdf,zip,tar,gz,exe,dll,so,bin,woff,ttf,class,jar,lock,csv,tsv,xlsx` | 逗号分隔的排除文件后缀名（大小写不敏感） |
| `attribution.filter.code-extensions` | `java,ts,js,vue,py,go,c,cpp,h,cs,php,rb,html,css,sql,sh,json,xml,yml,yaml` | 常见合法源码文件后缀（享有常规软上限豁免，但受硬上限约束） |
| `attribution.filter.max-file-size-kb` | `500` | 非代码/未分类文件允许的最大体积 (KB) |
| `attribution.filter.max-diff-size-kb` | `100` | 非代码/未分类文件允许的最大 Diff 体积 (KB) |
| `attribution.filter.max-file-lines` | `5000` | 非代码/未分类文件允许的最大总行数 |
| `attribution.filter.hard-max-file-size-kb` | `2048` | 核心代码文件强制硬上限体积 (KB)，超过强制过滤 |
| `attribution.filter.hard-max-diff-size-kb` | `500` | 核心代码文件强制硬上限 Diff 体积 (KB)，超过强制过滤 |
| `attribution.filter.hard-max-file-lines` | `10000` | 核心代码文件强制硬上限总行数，超过强制过滤 |
| `attribution.filter.filter-binary` | `true` | 是否自动过滤二进制文件 |
| `attribution.filter.filter-logs` | `true` | 是否自动识别并过滤日志文件或日志格式内容 |

---

## 🔍 核心多维过滤流水线 (Rules Pipeline)

过滤器按以下严格的优先级顺序执行检测，任何一项匹配成功即触发跳过：

### 1. 精确文件名黑名单校验 (Exclude Filenames)
* **原理**：提取规范化路径后的基准文件名（Basename），进行大小写不敏感比对。
* **目标场景**：针对各类跨语言的包管理器锁定文件（如 `package-lock.json`、`pnpm-lock.yaml`、`go.sum`、`Cargo.lock` 等）。
* **重要意义**：彻底解决像 `package-lock.json` 这类具有 `.json` 扩展名但本质是锁定文件的非人写代码，避免因进入代码扩展名白名单而被放行。

### 2. 目录与路径黑名单校验 (Exclude Paths)
* **原理**：统一路径分隔符为 `/`，检查路径是否以黑名单目录开头，或包含指定目录段（如 `/vendor/`、`/Pods/`）。
* **目标场景**：排除被提交进仓库的第三方依赖源码（`vendor/`、`Pods/`、`third_party/`）以及打包编译生成目录（`dist/`、`build/`、`coverage/` 等）。

### 3. 正则模式黑名单校验 (Exclude Patterns)
* **原理**：使用预编译的正则表达式对规范化相对路径执行全文搜索匹配。
* **目标场景**：排除压缩混淆代码（`*.min.js`、`*.min.css`）、IDL/Protobuf 自动生成的桩代码（`*.pb.go`、`*_pb2.py`）、SourceMap（`*.map`）、测试快照（`*.snap`）以及巨型配置文件（`*.pbxproj`）。

### 4. 后缀名排除校验 (File Extension Exclusion)
* **原理**：截取文件路径中的最后一个点之后的后缀名，判断是否属于 `excludeExtensions`。
* **目标场景**：常规非文本文件（如 `.log`, `.png`, `.zip`, `.pdf`, `.jar` 等）。

### 5. 二进制文件智能检测 (Binary File Detection)
若 `filterBinary` 为 `true`，将进行双重深度检测：
* **Diff 头校验**：检测 Git Unified Diff 中是否含有 `Binary files ` 或 ` differ\n`。
* **空字符（Null Byte）透传校验**：检测 `code` 或 `diff` 字符串中是否含有 `\0`。

### 6. 代码白名单与硬/软限制 (Code Extensions & Limits)
* **修复白名单越权豁免**：
  - **属于 `codeExtensions` 的文件**：允许超出常规 5000 行软上限（适应如 Vue 单体等大型源码文件），但**严格受制于硬上限**：
    - 代码体积 $\le 2048\text{ KB}$
    - Diff 体积 $\le 500\text{ KB}$
    - 代码行数 $\le 10000$ 行
    超过硬上限的文件认定为数据转储或失控文件，予以过滤。
  - **不属于 `codeExtensions` 的文件**：严格执行常规软上限（$500\text{ KB}$ / $100\text{ KB}$ / $5000$ 行），并接受第 7 步的日志抽样检测。

### 7. 日志文件与日志特征识别 (Log Detection)
针对非代码白名单文件，截取前 20 行抽样检测：
* 匹配常见时间戳（如 `2026-06-11 09:10:08`）与日志级别关键字（`INFO`, `WARN`, `ERROR` 等）。
* 有效行数 $\ge 3$ 行且特征匹配率 $\ge 30\%$ 时，判定为日志片段并过滤。

---

## 🚀 过滤在 Webhook 层的执行流图

```mermaid
graph TD
    A[收到 /api/coding/doMerge 请求] --> B[解析 detail 获取文件变更列表]
    B --> C{遍历每个文件}
    C -->|1. 文件名黑名单| D1[匹配 package-lock.json / go.sum 等]
    C -->|2. 目录黑名单| D2[匹配 vendor/ / Pods/ / dist/ 等]
    C -->|3. 模式黑名单| D3[匹配 *.min.js / *.pb.go / *.map 等]
    C -->|4. 后缀黑名单| D4[匹配 log / png / zip 等]
    C -->|5. 二进制检测| D5[检测 Diff 指示器及 null 字节]
    
    D1 -->|命中| H[标记为 Skip 过滤移除]
    D2 -->|命中| H
    D3 -->|命中| H
    D4 -->|命中| H
    D5 -->|命中| H
    
    D5 -->|未命中| E{是否为合法代码后缀?}
    E -->|是| F1{是否超过硬上限?}
    F1 -->|行数>10000 或 体积>2MB| H
    F1 -->|未超硬上限| I[保留并加入分析列表]
    
    E -->|否| F2{是否超软上限或符合日志特征?}
    F2 -->|行数>5000 或 体积>500KB 或 识别为日志| H
    F2 -->|否| I
    
    H --> J{是否为最后一个文件?}
    I --> J
    
    J -->|否| C
    J -->|是| K{过滤后列表是否为空?}
    K -->|是| L[直接返回 200 skipped 响应]
    K -->|否| M[包装任务并推入 Redis Queue 异步分析]
```
