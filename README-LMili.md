# LagMonitor — LMili 适配版

上游：[TuxCoding/LagMonitor](https://github.com/TuxCoding/LagMonitor)（MIT，见 `LICENSE`，
原作者 games647 等），基于 commit `a9a9817df9676e0db57464a3bead4708a3b17b3a`（2023-03-31，
版本 1.17.3）移植。同一个 jar 可运行于 Bukkit / Paper / Folia / LMili。

## 适配方式

调度抽象复制自 LMili-Plugin-Template 的 universal 模板，位于
`com.github.games647.lagmonitor.lmili.scheduler`（PlatformDetector + SchedulerAdapter）。
探测顺序 LMili → Folia → Paper → Bukkit；Folia/LMili 适配器类只在确认平台后才加载，
纯 Bukkit 上不会因缺类报错。LMili 上所有任务走统一调度（`Mili.scheduler()`），
**不自建线程/线程池/Timer**。模板接口另加了两个本插件需要的方法：
`runAsyncRepeating`（异步周期任务）与 `callGlobal`（`callSyncMethod` 等价物）。

| 原调用 | 改为 |
|---|---|
| `runTaskTimer`（TPS 历史、Ping） | `scheduler.runRepeating`（global） |
| `runTaskTimerAsynchronously`（数据库保存 ×3） | `scheduler.runAsyncRepeating` |
| `runTask`（注入类：socket/security/tinyprotocol late-bind） | `scheduler.runGlobal` |
| `runTaskAsynchronously`（monitor paste、CPU graph） | `scheduler.runAsync` |
| `runTaskLater`（玩家 join 后记 ping） | `runDelayed` + `runForEntity(player)` |
| Ping 周期采样读玩家状态 | 逐玩家 `runForEntity`（区域线程） |
| `callSyncMethod`（MonitorSaveTask 取世界/玩家快照） | `scheduler.callGlobal` |
| `java.util.Timer` 线程阻塞检测（10ms） | `runAsyncRepeating` 每 1 tick（50ms） |
| `java.util.Timer` monitor 采样（100ms） | `runAsyncRepeating` 每 2 tick |
| `parallelStream` 算世界文件夹大小 | 顺序执行（common ForkJoinPool 属自建线程） |
| `/tasks` 枚举 BukkitScheduler 待执行任务 | Bukkit/Paper 保留原逻辑；Folia/LMili 无此列表，命令直接说明不可用 |

`onDisable` 显式取消全部已调度任务（Bukkit/Folia 本会自动取消，LMili 统一调度任务
靠此收尾）。`RollingOverHistory` 的 add/getAverage/getLastSample 改为 synchronized
（Ping 采样改为逐实体任务后可能并行）。

## 描述文件

- `plugin.yml`：加 `folia-supported: true`、`mili-supported: true`。
- `lmili.json`（新增，jar 根目录）：id `games647.lagmonitor`、type `plugin`、
  trust `LOCAL`、mainClass `com.github.games647.lagmonitor.LagMonitor`
  （通用插件声明 mainClass 供 LMili 检查）。版本走 Maven 资源过滤 `${project.version}`。
- 未加 `paper-plugin.yml`：本插件靠反射访问 CraftBukkit/NMS 内部类
  （TinyProtocol、timings、tasks），Paper 插件的类加载隔离会使这些反射失效；
  以 Bukkit 插件形式在 Paper 上加载则一切照旧。Folia/LMili 读的是 `plugin.yml`。

## 构建变更

- `pom.xml`：Java 10 → 17（适配层用了 switch 表达式；Paper 1.20.4 本就要求 Java 17）。
- `spigotApi` 1.19.4 → 1.20.4：1.19.4 的 paper-api 不含 Folia 调度类型，
  1.20.4 是首个带该类型的版本线。`plugin.yml` 的 `api-version` 保持 1.16 不变。
- 新增 provided 依赖 `io.github.xucy10:lmili-api:26.2-R0.3`（Maven Central，
  运行时由 LMili 服务端提供）。
- 顺手修上游既有编译错误：`ForwardLogService.getRequesteApiVersion()` 拼写错误且带
  `@Override`，与 slf4j-api 2.0.7 接口不符、无法编译；删掉该重复方法。

## 已知限制（Folia / LMili）

- 无单一主线程：线程阻塞检测与 monitor 采样监控的是 global/统一调度线程，
  **不覆盖区域 tick 线程**；TPS 历史在 LMili 上按统一调度周期计时，
  读数会趋近 20，不能当作区域 TPS。ping、graph、数据库保存等其余功能不受影响。
- `monitor-database` 的世界快照（loadedChunks/实体数）在 global/统一线程上读取，
  不拥有区域状态，属 best-effort，可能与区域线程的并发修改竞态。
- 反射类功能（traffic-counter、timings、socket/security 注入）在新版服务端上
  本就可能因内部类变化失效，与本次调度移植无关，未做验证。

## 验证状态

- Maven 全量构建**未完成**：本机内存紧且 Maven 经代理拉中央仓库超时
  （git-commit-id-plugin 解析阶段卡住），未产出 jar。
- 替代验证：javac（JDK 25，`--release 17`）编译全部 71 个主源码文件通过
  （83 个 class），classpath 为 paper-api 1.20.4 + lmili-api 26.3-R0.2 + 其余
  pom 依赖 jar；唯一例外 `org.bukkit.command.defaults.TimingsCommand` 在
  spigot-api 里、hub.spigotmc.org 对本机返回 403，验证时用同签名 stub 代替，
  正常网络下 Maven 会从 hub 拉到真身。
- 未做任何服务端实机运行验证（Bukkit/Paper/Folia/LMili 均未）。
