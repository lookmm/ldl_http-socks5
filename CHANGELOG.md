# 更新日志

本项目版本号与更新通道元数据以仓库根目录 `version.json` 为准，APK 附件见 [Releases](https://github.com/lookmm/ldl_http-socks5/releases)。

## v0.5.19 — 2026-11-29

### 改进

| 项 | 说明 |
| --- | --- |
| 安装包缓存复用 | 下载完成且校验通过的 APK 按版本号缓存在 `cacheDir/updates/`，首次安装被「未知来源」权限拦下后，授权返回再点安装直接复用缓存，不再重下 27MB |
| 下载源优先级 | GitHub 原生地址置首，直连失败立刻换成同一源的代理通道（逐源交替，不再等全部直连跑完），ghfast / gh-proxy 反代降为兜底，省去约两分钟无效等待 |
| 构建签名固定 | 独立的 release keystore（证书与历史 debug 签名同源，SHA-256 `5DD4:9849:...:7E55:1C56`）经 `local.properties` 注入 `signingConfigs`，debug / release 共用，杜绝换机或重装系统后签名漂移导致老用户无法覆盖升级 |

## v0.5.18 — 2026-11-29

### 修复

| 项 | 说明 |
| --- | --- |
| 无法调起安装器 | 补齐 REQUEST_INSTALL_PACKAGES 权限与 FileProvider 配置（authority `io.github.lookmm.ldlproxy.updatefile`），点击更新可正常拉起系统安装页 |
| 未知来源授权 | 未授予「安装未知应用」权限时自动跳转系统设置页引导 |
| 版本元数据源顺序 | raw 与 GitHub 反代优先、jsdelivr 降为兜底，避免快照缓存导致误判已是最新 |
| 下载体验 | 支持进度回调与取消操作，源停滞 15 秒自动切换 |

## v0.5.15 — 2026-11-21

### 修复

| 项 | 说明 |
| --- | --- |
| 顶部提示不再常驻 | 标题栏下方提示改为 8 秒自动消退，切换页面不再三页同时挂着同一句 |
| 更新完成即清提示 | 四项规则集下载成功后，「需先点下面开始下载更新」这类旧提示立刻清除 |

## v0.5.14 — 2026-11-21

### 变更

| 项 | 说明 |
| --- | --- |
| 项目代号统一 | 工程名、日志 TAG、VPN 会话名与请求 User-Agent 统一为 `LDLProxy`，不再包含旧代号 |
| 发布件命名 | APK 附件更名为 `LDLProxy-x.y.z-debug.apk`，历史版本附件同步更名，下载地址随之更新 |
| 首页示例图 | README 示例图替换为新版首页「已连接」界面 |

### 升级说明

- 忽略网段与忽略域名改用新的存储命名空间（`ldl_proxy`），升级后需重新设置自定义条目；节点配置与授权状态不受影响
- 已安装旧版本：App 内点「检查更新」即可升级
- 首次安装：前往 Releases 下载 `LDLProxy-0.5.14-debug.apk`

## v0.5.12 — 2026-11-21

### 新增 / 修复

| 项 | 说明 |
| --- | --- |
| 忽略网段支持单个 IP | 填 `192.168.1.5` 自动补 `/32`，不再要求手写掩码；非法掩码与越界 IP 仍会被拒绝 |
| 忽略域名支持通配符 | `*.example.com` 生成 `.example.com` 规则，只匹配子域；`example.com` 匹配该域及其全部子域 |
| 内置 localhost 直连 | `localhost` 与 `*.localhost` 可直接加入忽略域名，本地开发服务不被代理拦截 |

### 界面优化

| 项 | 说明 |
| --- | --- |
| 节点信息兜底 | 节点名为空时以 `user***@host:port` 或 `host:port` 展示，避免出现「当前节点：（HTTP）」空括号 |
| 错误提示卡片化 | 连接失败提示由长段红字改为圆角卡片：顶部「连接失败」标题 + 折叠正文，超过 40 字可点「详情」展开 |
| 输入提示同步 | 规则页网段提示改为「IP 或网段」，域名提示补充 `*.example.com`、`localhost` 示例 |

### 升级方式

- 已安装旧版本：App 内点「检查更新」，或在设置里下载后直接安装（自动升级通道已内置，无需 adb）
- 首次安装：前往 Releases 下载 `LDLProxy-0.5.12-debug.apk`
- 配置兼容：忽略列表与节点配置仍在原 prefs 中，升级不丢失

## v0.5.11 — 2026-11-20

- 恶意 / 钓鱼域名清单改为内联 `domain_suffix` 数组，摆脱 `rule_set source` 格式限制，对脏行容错
- 自该版本起整体以 GPL-3.0 授权，补齐 `LICENSE`、`THIRD_PARTY_NOTICES.md`、`USER_GUIDE.md`

更早版本请见 [Releases](https://github.com/lookmm/ldl_http-socks5/releases)。
