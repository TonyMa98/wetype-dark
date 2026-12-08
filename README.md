# wetype-dark

微信输入法（WeType）的 LSPosed 模块，给键盘换成自己的配色：亮色 / 深色 / 极暗三套皮肤、面板磨砂、按键自绘、候选词与功能键统一取色，并附带一个实时调色台。1.1 起额外支持澎湃 OS（HyperOS）全面屏键盘底栏适配。

> 仓库同时包含模块源码（`app/`）与已编译的 Release 包；源码只用于编译与学习，不做二次分发授权。

<img src="screenshots/01-cover.png" width="820" alt="wetype-dark">

## 功能图解

<img src="screenshots/02-palette.png" width="820" alt="配色：面板色 / 主题色 / 按键色 / 描边 / 阴影全部可调">

<img src="screenshots/03-scenes.png" width="820" alt="极暗 / 亮色 / 暗色随场景切换">

<img src="screenshots/04-per-app.png" width="820" alt="按应用指定皮肤，跟随系统深色模式">

<img src="screenshots/05-params.png" width="820" alt="按键投影、颜色分项参数调节">

<img src="screenshots/06-web-preview.png" width="820" alt="网页端实时预览：电脑上调色，手机端即时生效">


## 功能

- **三套皮肤**：亮色圆角 / 亮色直角 / 深色 / 极暗，支持按应用单独指定（逐应用模式）。
- **面板磨砂**：ColorOS / 澎湃 OS 原生背景模糊，面板自身一层半透明色层，圆角与模糊同源。
- **按键自绘**：键面渐变色、描边、投影、键帽圆角都可调，字母 / 数字 / 符号 / 表情 / 手写各页统一。
- **候选栏 / 功能键**：候选条底色、候选词文字色、右侧 AI 表情 / 剪贴板 / 收起三颗功能键配色统一。
- **悬浮键盘**：拖动面板不糊屏，表情页有独立底色，横屏悬浮底部不再出现满宽长条。
- **HyperOS 底栏适配**：解锁澎湃 OS 对第三方输入法全面屏键盘底栏的限制，底栏与键盘面板同色同圆角无接缝；设置页可单独开关（默认开）。
- **实时调色台**：内置网页调色台，改完即时下发到键盘，不用重启输入法。

## 编译

```bash
# 依赖：JDK 17、Android SDK（API 36）、Gradle 9.x
export JAVA_HOME=/path/to/jbr-17
export ANDROID_HOME=/path/to/android-sdk
gradle :app:assembleDebug
```

- 产物：`app/build/outputs/apk/debug/app-debug.apk`
- `app/libs/libxposed-api-102.jar` 是 Xposed API（compileOnly），其余依赖走 maven；
- `local.properties` 不入库，自己填 `sdk.dir`；

## 安装

1. 设备需要 Magisk / KernelSU + **LSPosed**（Android 9 以上）。
2. 安装 `wetype-dark-v1.x.apk`。
3. 在 LSPosed 里启用本模块，作用域勾选 **微信输入法**（`com.tencent.wetype`）。
4. 重启微信输入法进程（或重启手机），重新唤起键盘即可。

> 首次使用建议先备份微信输入法自己的皮肤设置，本模块只改绘制层，不改宿主配置。

## 兼容性

- 微信输入法：**4.0.2**（本版适配；4.0.1 及更早版本未验证，宿主类名混淆后可能失效）
- 系统：Android 15/16 常规可用；**澎湃 OS 3.0（HyperOS 3）** 的输入法底栏适配已验证

## 已知限制

- 只对**自绘键盘**生效，宿主自带的第三方皮肤资源不会被改写。
- 横屏悬浮与分体键盘的宿主行为不稳定，个别机型切换后偶发面板底色丢失，重新唤起一次可恢复。
- 不修改微信输入法数据，不联网上报，无遥测。

## 更新日志

### v1.1
- **适配微信输入法 4.0.2**（versionCode 60201）
- 新增「HyperOS 底栏适配」开关：移植澎湃 OS 全面屏键盘底栏解锁（`ro.miui.support_miui_ime_bottom` 校验、`InputMethodServiceInjector` / `InputMethodBottomManager` 注入与尺寸补偿），底栏与面板同色、圆角一致
- 深色 / 极暗皮肤下，澎湃剪切板弹层（面板、分类胶囊、词条卡片、标题按钮）统一按暗色配色，与底栏无接缝
- 设置页新增开关行，导入 / 导出配置包含该项

### v1.0
- 亮色 / 深色 / 极暗三套皮肤与逐应用模式
- 面板磨砂、按键自绘、候选栏配色
- 悬浮键盘：拖动不糊屏、表情页补底、横屏悬浮去底部长条

## 许可

见 [LICENSE](LICENSE)：仅授权个人非商业使用，禁止二次分发与反编译再发布。
