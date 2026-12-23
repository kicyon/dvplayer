# 自定义源作者样例（schema 2 / revision 1）

本目录是公开、纯合成的作者包，不包含真实站点、凭据、密钥或可播放素材。`example.com` 只用于离线夹具匹配；不要对样例执行真实播放验收。

## 文件

| 文件 | 用途 |
| --- | --- |
| `dvplayer.d.ts` | 注册对象、`env`、方法、请求响应和设置字段的类型声明 |
| `vod.js` | 首页、联动筛选、游标列表、搜索、详情、分集、多线路和冷启动元数据 |
| `live.js` | 频道、频道游标、节目单、直播与回看播放单元 |
| `vod.test.json` | 14 个点播用例和 12 个固定 HTTP 响应 |
| `live.test.json` | 10 个直播用例和 8 个固定 HTTP 响应 |

完整契约见 `../../../docs/CUSTOM-SOURCE-V2.md`。

## 离线验证

在 `core` 目录执行：

```bash
cargo build -p dvplayer-media --example custom_source
bin=target/debug/examples/custom_source
samples=../samples/custom-source/v2

$bin check $samples/vod.js
$bin test $samples/vod.js $samples/vod.test.json
$bin check $samples/live.js
$bin test $samples/live.js $samples/live.test.json
```

预期结果分别为 `passed: 14 / total: 14` 和 `passed: 10 / total: 10`，且 `network: "disabled"`。夹具未命中会返回 `FIXTURE_MISS`，不会访问真实网络。

## 全新目录制包与回读

```bash
out=$(mktemp -d)
unset DVPLAYER_SOURCE_KEY

$bin pack $samples/vod.js $out/vod.enc
$bin inspect $out/vod.enc
$bin verify $out/vod.enc

$bin pack $samples/live.js $out/live.enc
$bin inspect $out/live.enc
$bin verify $out/live.enc
```

`pack` 不覆盖已有路径，并回读比较源和图标。`inspect` 对加密包只输出包头摘要，预期 `locked: true`；`verify` 才解包并重新注册。未设置 `DVPLAYER_SOURCE_KEY` 时使用核心内置公共回退密钥；私有包应通过独立渠道提供独立密钥，不能把密钥提交到仓库。

## 作者检查清单

- 只声明实际实现的 `features` 和实际需要的域名、媒体域、图片域及能力。
- ID 稳定且不含业务含义给客户端解析；分页游标原样回传，条件变化时清空下游值和游标。
- 播放线路不能为空；无有效地址时返回稳定错误，不暗换集或线路。
- 回看只给已结束、允许回看且有 `playItemId` 的节目；未来节目不可播放。
- 错误和日志不包含查询串、请求头、响应原文、密钥或敏感设置。
