# 屏蔽词 Demo（Android）

> 在淘宝 / 京东 / 拼多多的列表里，按关键词把**整张商品卡**盖掉。
> 纯本机运行、零第三方依赖、不联网。

一个 Android 无障碍服务（Accessibility Service）Demo：读取当前屏幕上的文字，
命中屏蔽词后，找到这张卡片的完整容器，在它上面盖一块遮罩（图片 + 标题 + 价格一起盖）。

只盖文字没用——商品卡是「图片 + 标题」的复合结构，所以这个项目的重点一直是
**定位整张卡**，而不是高亮几个字。

- **版本**：0.12（versionCode 12）
- **系统**：Android 8.0+（minSdk 26，targetSdk 35）
- **安装包**：[`dist/KeywordBlocker-0.12.apk`](dist/KeywordBlocker-0.12.apk)（约 640 KB）
- **支持范围**：淘宝、京东、拼多多

---

## 功能

- 在配置页直接勾选目标 App，不显示包名。
- 屏蔽词**回车即录入**，以带 `×` 的小标签展示，不占垂直空间。
- 命中后盖住**整张卡片**，矩形来自节点的真实 `getBoundsInScreen()`，不是固定尺寸框。
- 遮罩跟随纵向滚动；只跟 `scrollDeltaY`，忽略自动轮播产生的横向增量。
- 扫描放在后台线程，主线程只做平移和重绘，避免淘宝这种大页面把主线程堵死。
- 无障碍遮罩使用 `TYPE_ACCESSIBILITY_OVERLAY`，**不需要悬浮窗权限**。
- 无网络权限、无第三方 SDK，规则只存在本机 `SharedPreferences`。

---

## 安装

### 直接安装

下载 [`dist/KeywordBlocker-0.12.apk`](dist/KeywordBlocker-0.12.apk)，传到手机后点安装，
允许「安装未知应用」即可。APK 用仓库外的 demo 证书签名，仅供测试。

### 从源码构建

需要 JDK 17 和 Android SDK（`ANDROID_HOME` 指向 SDK 目录即可，不需要 Android Studio）：

```bash
./gradlew assembleDebug
# 产物：app/build/outputs/apk/debug/app-debug.apk
```

Windows 下用 `gradlew.bat`。也可以在 Android Studio 里直接打开项目运行。

> 仓库没有提交 `local.properties`，构建时会用 `ANDROID_HOME` 或 `ANDROID_SDK_ROOT`
> 找 SDK；在 Android Studio 里打开会自动生成。

### 启用

安装后进入：**设置 → 无障碍 → 开启「屏蔽词 Demo」**。

> `adb install -r` 覆盖安装会清空无障碍开关，更新完要重新启用一次。

---

## 使用

1. 打开 Demo，勾选要生效的 App（淘宝 / 京东 / 拼多多）。
2. 输入屏蔽词，按回车加入列表。
3. 切到目标 App 的搜索页或推荐流，命中的卡片会被盖住。
4. 配置即时保存，没有「保存」按钮。

页面里会出现「大家都在搜」「筛选」「品牌」这类大块区域，它们不会被误盖：
定位时会校验「有价格」或「有商品大图」，两者都没有的容器不算商品卡。

---

## 它是怎么工作的

```
滚动 / 内容变化事件
   ↓
遍历当前窗口节点树（限制节点数上限，避免超大页面截断）
   ↓
text 与 contentDescription 一起做归一化后匹配
   ↓
从命中的文字节点「向上爬」，找到整张卡片的容器
   ↓
在卡片完整 bounds 上盖一块遮罩（图片 + 文字一起盖掉）
```

### 怎么找到「整张卡」

系统不会告诉你「这是一张卡片」，但**不能靠猜尺寸**。现在按系统语义逐级定位，
矩形全部来自节点真实的 `getBoundsInScreen()`（`CardResolver.kt`）：

1. **`collectionItemInfo`** —— 框架直接说明「这是列表第几行第几列」，带该属性的节点就是列表项根节点。
2. **列表容器的直接子项** —— 找到 `isScrollable` 的父节点（RecyclerView / ListView），它的子节点就是一张卡。
3. **兄弟比对** —— 父节点下有多个尺寸相仿的兄弟时，自己就是列表项。
4. **可点击祖先** —— 整卡通常可点击。

每级都过尺寸校验：宽度 ≥ 屏宽 30%，高度在 [3.5%, 62%] 屏高之间；超过 62% 说明已经爬到列表或整页，立即停。

最后还有一道「是不是商品卡」的校验，满足其一即可：

- 卡里有**价格文字**：`¥` / `￥`，或「数字 + 元」（淘宝新版写成 `3099.00元`）；
- 卡里有一张占面积 ≥ 10% 的 `ImageView`。

> 京东的商品主图是自绘 View 而不是 `ImageView`，只认「有图」会把京东的卡全拒掉，
> 所以「有价格」是京东能盖住的关键判据。

> 淘宝首页实测：`折叠屏手机膜` 卡的容器是 `LinearLayout [27,1303][619,2152]`，
> 命中标题在 `[54,1921][593,1979]`，遮罩落在 `[27,1303][619,2152]`，像素级一致。

### 标题里的坑

- **京东**：标题里插了零宽空格，`OPPO` 的实际字符是 `O\u200BP\u200BP\u200BO`。
  肉眼完全一样，`contains("oppo")` 永远匹配不上。`TextNorm` 会剥掉
  U+200B/200C/200D/FEFF/软连字符等不可见字符，并做 NFKC（全角→半角）归一。
- **拼多多**：`TextView.text` 只给**截断后的短标题**，完整标题在 `contentDescription`。
  匹配时同时看 `text` 和 `contentDescription`。
- **京东**：卡片根节点的 `contentDescription` 是聚合好的
  「自营,标题,补贴价,原价,明日达」，直接拿来匹配比逐个文字节点更稳。
- **淘宝新版搜索页**：每张卡其实是**一个自绘的 `View`**，内部没有子文字节点，
  整段文案都在 `contentDescription`，价格写成 `3099.00元` 而不是 `¥3099`。
- **节点数量**：淘宝新版一页能到 1300+ 个节点，扫描上限已从 1000 提到 5000，
  否则后面的卡会被直接截断（表现：首屏能盖，往下滑就漏）。

### 滚动跟随与性能

- 只跟随**纵向**增量 `scrollDeltaY`。页面里的自动轮播会持续上报 `TYPE_VIEW_SCROLLED`
  且 `scrollDeltaX != 0`；把 `dx` 也叠加会让遮罩被一次次往左推、再被重扫拉回来，
  看起来就是「盖一下、往左跳、再盖一下」。横向滚动不影响卡片纵向位置，直接忽略。
- 扫描在后台线程 `kb-scan` 上跑，主线程只按 `dy` 平移并 `invalidate`。
  淘宝一次全树扫描要 0.9–1.8 秒，放在主线程会把滚动事件憋住，表现就是
  「拖着不跟手、停下好几秒才盖」。
- 多次扫描会合并，两次扫描之间至少间隔 400ms，避免内容变化事件把扫描打成死循环。
- 扫描结果没变化时跳过重绘；滚动停下 300ms 后再补一次精扫校正。

> ColorOS 有个坑：滚出屏幕的子节点会被裁成**上下颠倒**的矩形（`top > bottom`）。
> 这类节点不能整棵剪掉，因为子节点可能仍然可见——只跳过它自己、继续下钻。

---

## 已知限制

- **纯图片内容**：品牌名只印在图上、节点树里没有文字时无法命中，只能上 OCR。
- **拼多多短标题**：`text` 只有前 5–8 个字，完整标题在 `contentDescription`；
  如果两个字段都没有品牌名，仍然救不了。
- **遮罩留空洞**：只能盖、不能改布局，列表不会回流。所以遮罩做成占位的灰块。
- **部分 App 有风控**：可能检测无障碍服务并限制功能，风险自担。
- **只适配了三个 App**：其他 App 的卡片结构需要另写规则。
- 包名是 `com.example.keywordblocker`，正式发布前建议改成自己的域名反写。

---

## 代码结构

```
app/src/main/java/com/example/keywordblocker/
├── model/Rule.kt              规则模型（apps / words / mode / action）
├── data/RuleStore.kt          SharedPreferences + JSON
├── engine/
│   ├── RuleEngine.kt          词匹配 + 归一化 + 正则缓存
│   ├── CardResolver.kt        ★ 文字节点 → 整卡容器
│   └── NodeScanner.kt         遍历节点树 / 调试 dump
├── service/
│   ├── BlockerService.kt      无障碍服务：事件调度 + 后台扫描 + 滚动跟随
│   └── OverlayLayer.kt        全屏单窗口，批量画遮罩
└── ui/MainActivity.kt         配置页
```

调试：`adb logcat -s KB-PERF KB-SCROLL KB-DUMP`；抓取当前页面节点树可发送广播
`am broadcast -a com.example.keywordblocker.DUMP`。

---

## 签名

签名信息从根目录的 `keystore.properties` 读取，该文件和 `keystore/` 都在 `.gitignore` 里：

```properties
storeFile=keystore/demo.jks
storePassword=...
keyAlias=demo
keyPassword=...
```

没有这个文件时 `./gradlew assembleRelease` 仍可构建，但产物是未签名的
`app-release-unsigned.apk`。参考 [`keystore.properties.example`](keystore.properties.example)。

> 仓库里的 `dist/` APK 用的是本地 demo 证书，**不要**把它当作正式发布签名。
> 自己发布时请生成新密钥，并妥善备份。

---

## 里程碑

- [x] **M0 可行性**：Dump 工具，确认目标 App 文字可读
- [x] **M1 遮罩**：命中 → 找到整卡 → 盖住
- [ ] **M2 稳定**：滚动 30 秒不闪、不错位；继续压缩扫描范围
- [ ] **M3 体验**：一键加词（长按屏幕取词）、撤销、统计
- [ ] **M4 适配**：按 App 的 `viewId` / 结构写规则包
- [ ] **M5 兜底**：OCR 通道（仅对读不到文字的 App 启用）

---

## 隐私

- 没有网络权限，不会上传任何页面内容。
- 规则与勾选只存在本机 `SharedPreferences`。
- 无障碍服务只读取当前窗口的节点树，用于匹配与遮罩。

---

## License

[MIT](LICENSE)
