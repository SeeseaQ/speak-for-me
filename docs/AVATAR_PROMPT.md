# 病人页卡通形象 · 生成提示词（GPT Image 2.5）

> **用途**：给 `app/src/main/java/com/speakforme/app/ui/AvatarView.kt` 的正式形象做**设计参考**。
> 🔴 **跑出来的图不进 APK** —— 它是拿来照着写成矢量代码的，不是运行时资源。
> **风格参考素材**：postdeck 插件里的 `<user>/.workbuddy/skills/postdeck/moments/refs/imagery/deepseek/deepseek-chibi.jpg`（本机路径带用户名，故此处只写占位）

---

## 0. 用户分析：他们**能读懂**什么（先读这一节）

这一节不是"画像"，是**约束**——下面每一条都会变成提示词里的一个具体写法。

### 0.1 三个生理事实（有文献，且直接改变画法）

| 事实 | 出处 | 对形象的硬约束 |
|---|---|---|
| 🔴 老年人识别**愤怒 / 悲伤 / 恐惧**明显变差：**83% / 71% / 55%** 的研究发现年龄相关下降；而**快乐 / 惊讶 / 厌恶没有一致差异** | Ruffman et al. 2008 元分析（15 研究 / 962 年轻 + 705 老年，平均 70 岁）；Isaacowitz et al. 2007 汇总 | **表情库用「平静 + 快乐 + 惊讶」打底**，负性表情最多留一种、且夸张到不会误读 |
| 🔴 老年人看脸时**主要看嘴**，不是眼睛（注视点集中在嘴部，且瞳孔变小、N170 延迟） | Ginatempo et al. 2025, *J Neurophysiol*（17 年轻 vs 17 老年） | **嘴是主要表达器官** —— 嘴的幅度要比眼睛大，不能只靠眼睛做表情 |
| ✅ 快乐表情在呈现 **600 ms 以上**时，老年人识别与年轻人**无差异**；短于 200 ms 才明显下降 | 中科院心理所 2022（30 年轻 19–27 岁 vs 31 老年 68–78 岁） | 与「400 ms 平滑过渡、不许闪」本来就一致 —— **给足时间，它就看得懂。别为了"显得灵敏"缩短过渡** |

### 0.2 两条老年视觉的硬约束（直接影响配色）

- 🔴 **蓝色是最差的选择。** 晶状体随年龄黄化（**40 岁起、60 岁后加速**），像一层永久琥珀滤镜，**吸收短波长的蓝紫光**。蓝字在白底上的**实际**对比度约 **3.5:1**（远低于纸面计算值）。老年医学界有句原话：「**用蓝色传达意义，对增长最快的人群等于用隐形墨水**。」
  ⇒ ✅ **现有四个色值（暖琥珀身体 + 近黑轮廓 + 珊瑚腮红 + 琥珀强调）全部落在安全的暖光谱区 —— 不要换成冷色系。**
- 🔴 **对比度目标 7:1，不是 4.5:1。** 4.5:1 是**年轻眼睛**的最低线；对 70 岁的人只是"吃力"。现有方案里，形象**读得清不靠填充色，靠那条近黑闭合轮廓**（`#2B2017` 对白底约 **15:1**）—— **这条必须保住**，哪怕把填充色调淡。
- ⚠️ 附带：黄-白在老眼里近乎不可见；颜色感知范围还会向视野中心收缩（排到边角的色码≈灰阶）。⇒ **形状和位置永远要能独立于颜色传达信息。**

### 0.3 一条失语症特有的约束（不是常识，是临床指南）

`Stroke Trials CRE` 的《Developing aphasia-friendly resources》里，两条最容易被忽视的：

- 🔴 **Avoid childish pictures and use pictures that are made for adults.**
  ⚠️ **这一条直接否掉了「Q 版」**。头身比 1:1、大眼睛、糖果色 —— 那是**婴儿比例**，属于 childish。研究里老年人偏好的「cartoon-stylized」指的是**成人卡通**（皮克斯那种），**不是二次元幼态**。
- 🔴 **Avoid abstract graphics** —— 抽象符号在失语症人群里**常被误读**。
  ⇒ **纯抽象的几何体（一团光、一个色块）不是安全选项。** 形象必须是**可命名的具象形态**（"那是一只猫"「那是个小人」）。
- 附带三条：**不要太多图**（会变冗余和干扰）；每张图只讲**一个概念**；图与文字必须**紧密对应、无歧义**，避免**隐喻性**表达。

### 0.4 一个必须诚实说的窟窿

我查了两篇**直接测「老年人喜欢什么样的虚拟形象」**的研究，**结论互相打架**：

| 研究 | 被试 | 结论 |
|---|---|---|
| Straßmann et al. 2020, *JMIR* | 46 老年 + 84 学生（德国） | 老年人对**卡通拟人**形象的使用意愿最高、bonding 最强（而学生最低） |
| Man et al. 2026, *IJHCI* | 80 老年（中国） | **写实度**显著提升信任与能力感知；**拟人化程度无显著影响** |

⇒ **「像人 / 像动物 / 抽象」这个维度，文献给不出稳定答案。** 所以判据不能是「他们喜欢什么」（测不出来），只能是 **「他们能读懂什么」**（0.1–0.3 那些有硬证据）。
⇒ 也因此，**「不假装是人」这个说法上一版说得太满了**。修正后的口径：
**可以做卡通人形，但必须是成人比例、无职业符号、卡通到不可能被误认成真人。**

### 0.5 一条文化约束（不是文献，是我们自己的判断）

- 用户是**老年卒中后失语病人**，相当一部分来自**农村**。二次元那套视觉语言这个人群**读不懂**（不是不喜欢）。
- 🔴 **不用护士 / 医生 / 家人**：
  - **护士**：病房里**真的有护士** ⇒ 屏幕上一个护士，他会**按屏幕等人来**（这是**安全混淆**，不是审美问题）；护士形象还站在「管理他」那一侧，与「替你开口」的定位相反；且自带「疼不疼，1 到 10 分」的**量表感**，冲撞「不给病人打分」红线。
  - **家人的脸**：**冒充** + 无法兑现的期待（他会说「你扶我起来」，而它做不到）。

---

## 1. 三条先说清（这三条决定提示词怎么写）

**① 版权：只借风格，不借造型。**
DeepSeek 娘是有具体创作者的拟人形象（那张 refsheet 上带「知乎@光影伴我飞」水印）。造型元素——**鲸鱼尾 / 女仆装 / 蓝发 / 蕾丝**——一条都不要带进提交材料。能借的是它的**风格语言**：圆润 Q 版、平涂上色、五官占比大、轮廓干净。

**② 目标用户不是二次元受众。**
面对的是**老年卒中后失语病人**。美少女的调性跟「床边照护」不匹配，老年人对它的接受度也未知。⇒ 形象做成**中性、圆润、无性别、无服装细节**的小角色。

**③ 落点是矢量代码，不是位图。**
现在的 `AvatarView` 是**几十行 Canvas 代码**画的（`drawCircle` / `drawArc` / `drawPath`）。蕾丝、荷叶边、渐变发色、飘带——**画不出来**（或成本高得离谱）。⇒ 设定图必须**平涂、粗轮廓、大色块、零纹理**。

---

## 2. 硬约束（写死在提示词里，别删）

| 约束 | 为什么 |
|---|---|
| 正面、居中、正方形构图，四周留白 ≥ 15% | `AvatarView` 在方形 View 里居中画（`r = min(w,h) * 0.36f`） |
| 6 张图的角色位置 / 大小 / 缩放**像素级一致** | 状态之间是 **400 ms 插值过渡**，位置不一致切换时会「跳」 |
| 纯白或透明背景，无投影、无地面、无道具 | 要矢量化 |
| 平涂上色，**无渐变 / 无阴影 / 无高光 / 无纹理 / 无网点** | 同上 |
| 粗且**闭合**的轮廓线（约 5 px @1024） | 床边小屏可读 + 便于矢量化时填色 |
| 眼睛占脸宽 25–35%；但 🔴 **嘴才是主要表达器官** —— **嘴的幅度要大于眼睛** | 老年人看脸时注视点集中在**嘴部**（§0.1）。只靠眼睛做表情，老眼看不出 |
| 🔴 **不用负性表情**（愤怒 / 悲伤 / 恐惧）做状态区分，最多保留一种且必须夸张 | 老年人识别这三种明显更差（83% / 71% / 55%），且负性表情之间会**互相混淆**（§0.1） |
| **不许出现**：感叹号 / 汗滴 / 闪光线 / 运动残影 / 倒计时 | 硬约束 C5「不许催、不许闪烁」 |

**配色（沿用现有 App 调子，换形象不用改别的地方）**

| 用途 | 色值 |
|---|---|
| 身体 / 脸 | `#E8B26A` |
| 轮廓 / 五官 | `#2B2017` |
| 腮红 | `#E07B5F` |
| 强调（声纹、动作提示） | `#E8A33D` |

> 🔴 **不要换冷色系。** 上一版这里建议过一套蓝色方案（主色 `#2E3A6B` / 亮蓝 `#5B8FD6`）——**那个建议是错的**，理由不是审美是生理的：
> 老年人晶状体会随年龄黄化并**吸收蓝光**，蓝字在白底上的**实际对比度只剩约 3.5:1**；且蓝-绿在等亮度时会互相混淆。详见 §0.2。
> ⇒ **现有暖色四值是对的，保持不动。** 真要换，只能在暖光谱里换（琥珀 ↔ 陶土 ↔ 暖绿），且必须重新核 **7:1** 对比度。

### 2.1 取景与肢体：要身体，但**不要肢体语言**

**结论：保留身体（不做纯头像），但界面上只显示上半身；手臂保留轮廓、不做手势。**

判据只有一条 —— **这个部位在六个状态里会不会变？不会变的，就是装饰。**

| 部位 | 六个状态里会变吗 | 处置 |
|---|---|---|
| 眼 / 眉 / 嘴 / 腮红 | 全都变 | **核心** —— 承载全部情绪信息 |
| 躯干（前倾 / 收拢 / 直立） | 会变（在听 / 接住 / 平静） | **保留** —— 这是脸表达不了的那一部分 |
| 手臂（张开一点 / 收拢） | 只做**整体收放**，信息与脸重复 | 保留轮廓，**不做手势** |
| 腿 / 脚 | **一动不动** | **裁掉** —— 纯装饰，却吃掉约 40% 画高 |

**为什么不做「肢体语言」（挥手 / 比划 / 竖拇指）：**

- 🔴 老年人对小细节的分辨力下降（§0.1），手势的语义**读不出来**
- 🔴 **六张图的肢体位置必须像素级一致** —— 手是最容易漂的部位，是最大的返工来源
- 🔴 手势容易滑向「**催**」（招手＝快点），冲撞硬约束 C5
- 🔴 会重新引入「**它是个能帮忙的活物**」的身体期待 —— 这正是 §0.5 排除家人形象的同一条理由
- ⚠️ 现有 `AvatarView` 的五个参数（`eyeOpen` / `eyeSize` / `gazeY` / `smile` / `listenWaves`）**全是脸的**；加手臂＝新增一套参数和一条插值路径，收益低

**取景为什么必须收窄（不是审美问题，是数字）：**

- 现有实现 `r = min(width, height) * 0.36f` ⇒ **脸的直径占形象区短边的 72%**
- 若换成全身像，脸只剩形象区高度的 1/2.55 ≈ **39%** ⇒ **脸的面积只剩现在的 29%**
- 病人屏的形象区只占屏幕约三分之一（上面是形象、中间是问句、下面是三个大键），本来就不大；脸再缩到三分之一，对**老年低视力**人群是实打实的损失

⇒ **建议取景：头 + 肩到腰（半身），脸保持在形象区短边的 55% 左右。**
⚠️ **不必重出图** —— 出图只是设计参考，最终是矢量代码画的，**裁切与缩放在代码里做**（§8）。

---

## 3. 第 1 步 · 角色设定图（先只出这一张）

把 `deepseek-chibi.jpg` 当作**编辑参考图**挂上去（Edit image mode，1 张就够），然后：

```
Character reference sheet for a soft, rounded mascot that will be redrawn as pure vector code
for a bedside app used by elderly stroke patients with aphasia.

REFERENCE — read carefully
The attached image is a chibi character with a roughly 1:1 head-to-body ratio.
Take ONLY its style language: flat fill, rounded shapes, generous facial features,
one clean closed outline. DO NOT take its proportions, hair colour, wardrobe, props
or background. The output MUST have adult proportions (head-to-body about 1:2.5) even
though the reference does not. The reference is a style cue, not a proportion cue.

SUBJECT
One single genderless mascot with ADULT proportions — head-to-body ratio about 1:2.5,
not a chibi or toddler ratio. A round warm-amber body,
two simple mitten-shaped hands, no clothing, no hair, no accessories, no whiskers.
Readable as one solid silhouette at 48 px.

STYLE
Flat 2D vector illustration. One uniform, closed outline about 5 px at 1024 px.
Flat fills only: no gradients, no shading, no highlights, no texture, no halftone,
no drop shadow, no glow. Calm and reassuring, not energetic, not cute-aggressive.
Grown-up and steady — never childlike, never infantile, never "cute mascot" energy.

PALETTE — use exactly these four values and nothing else
body and face  #E8B26A
outline and features  #2B2017
cheek blush  #E07B5F
accent for sound waves and motion cues  #E8A33D
Everything else stays plain white.

LAYOUT
Front-facing, centered, neutral standing pose. The whole character fits inside a square
safe area with at least 15% margin on every side. Plain white background, no floor,
no shadow, no props, no text.

DO NOT INCLUDE
whale tail, maid outfit, lace, frills, ribbons, bows, long hair, cat ears, sparkles,
stars, exclamation marks, speech bubbles, watermark, signature.
```

**只借它的什么**：圆润度、平涂质感、五官占比、轮廓干净度。
**明确不要它的什么**：上面 DO NOT INCLUDE 那一串。

⚠️ 第一轮出来**先检查有没有残留**（蓝发 / 连衣裙 / 尾巴）。如果反复带出来，就改用下面这个更干净的做法：
**先人工筛出一张满意的设定图 → 后面 5 个状态全部拿「这张」当参考图**，不再碰 DeepSeek 娘。这样越往后越像自己家的角色，也不会残留别人的造型。

---

## 4. 第 2 步 · 六个状态（逐张单独生成，不要用一张 sheet）

**前五个**直接从 `AvatarView.State` 抄，一格对应一个；**第 6 个 `ATTENTIVE` 是这次新增的**（§5 里「认真接住」那一行，也就是「关心」），**现在代码里还没有这个状态** —— 怎么落见 §8。

| 状态 | 界面上那行字 | 表情与姿态 |
|---|---|---|
| `IDLE` | 我在这儿 | 平静，圆眼睛睁开，抿嘴的浅笑，两只手自然垂放 |
| `SPEAKING` | 在跟您说话 | 嘴微张像正在吐字，眼睛正常，手抬起一点 |
| `LISTENING` | 在听您 | 眼睛比平时略大，头向观众方向微倾，小抿嘴，**头两侧各两道声纹弧**（强调色），手张开 |
| `THINKING` | 我想一想 | 视线往上看（瞳孔靠上），眉微抬，嘴近乎一条平线，**手保持自然**，身体略微后靠（不做托腮那类手势，见 §2.1） |
| `HAPPY` | 好的 | 眼睛弯成上翘的月牙，**嘴明显上扬**（笑的主要载体是嘴，见 §0.1），腮红可见 |
| `ATTENTIVE` | （复述他自己说出的那个意思） | 🔴 **认真，但不是难过**：视线**正对观众**、眼睛略大但不夸张、眉略抬、嘴是一条柔和的闭合线、手收拢贴近身体。<br>⚠️ **不许画出「心疼 / 担忧 / 悲伤」** —— 那是俯视（§5.2） |

每张都用这个模板（把 `{}` 换掉就行）：

```
Same character, same camera, same framing, same scale, same position as the reference image.
Change ONLY the expression and the pose — nothing else.

Expression and pose: {把上表对应那行翻成英文写在这里}

Keep the palette identical. Keep the outline weight identical.
Do not move or resize the character. Do not change the background.
Do not add or remove any design element.
```

**六张的 `{Expression and pose}` 分别照抄这一句**（其余句子照模板原样）：

| 状态 | 直接抄这一句 |
|---|---|
| `IDLE` | `Calm and settled. Round eyes open at normal size, closed mouth with a very slight relaxed smile, both hands hanging naturally.` |
| `LISTENING` | `Attentive and leaning in. Eyes slightly larger than normal, head tilted a little toward the viewer, lips gently closed, two sound-wave arcs on each side of the head, hands open.` |
| `THINKING` | `Effortful thinking, NOT confusion. Gaze lifted upward, eyebrows slightly raised, mouth almost a flat line, hands kept relaxed at the sides, body settled slightly back.` |
| `SPEAKING` | `Speaking. Mouth open as if forming a word, eyes normal, one hand lifted slightly.` |
| `HAPPY` | `Pleased. Eyes curved into upward crescents, mouth clearly turned up (the mouth carries the smile, not the eyes), cheeks blushed.` |
| `ATTENTIVE` | `Attentive and serious, NOT sad. Gaze straight at the viewer, eyes slightly larger than normal but not wide, eyebrows slightly raised, mouth a soft closed line, hands drawn in close to the body. Do not add any worried, pitying or tearful quality.` |

**为什么不用「一张六格 sheet」**：sheet 的优势在**连续动画帧**的一致性。但你要的是 **6 个离散状态**，每格都想要全分辨率——1K 下五格横排每格只有约 200 px 宽，五官根本看不清，落到矢量代码时反而更难做。一致性由「参考图 + 连续性锁」保证就够了。

> 如果你还是想看一张 sheet 的整体感觉：**3 + 2 两行、16:9、1K、Medium**，当效果预览用，别当生产稿。
---

## 5. 反应库：什么事件 → 什么反应

🔴 **总原则：反应由「真实发生的事」触发，不许由计时器触发。** 形象的每一次变化，病人都应该能说出"因为刚才发生了 X"。没有因果的笑叫表情包，三天就变墙纸。

| 触发事件 | 形象的反应 | 界面上那行字 | 🔴 不能做的 |
|---|---|---|---|
| 无操作，待机 | 平静松弛（**很轻的**浅笑，不是营业式微笑） | 我在这儿 | 不许自己表演、不许闪、不许有倒计时 |
| 检测到他发声 / 有动作 | 专注：眼睛略大、头微倾、**声纹浮出**、手张开 | 在听您 | 不要催他"说清楚"、不要露出等不及 |
| 正在破译 / 处理 | 视线往上、眉微抬、嘴近平线 —— **「我在努力想」** | 我想一想 | 🔴 **不做「困惑脸」**（见 5.1） |
| 正在念出结果 | 嘴跟着声音开合，幅度**明显大于**眼睛 | 在跟您说话 | 不要替他加话、不要改他的意思 |
| **信息增益收敛成功** | **明确地为他高兴**（眼睛弯、笑明显、腮红可见） | 好的 | 🔴 这是**唯一的奖励信号**，不能满地都是 |
| 他连续几次没表达成功 | 回到平静，**不评价** | 我在这儿 | 🔴 不许出现「没听懂 / 失败 / 再试一次」 |
| 他说出一个身体不适（疼 / 冷 / 想翻身） | **认真接住**：动作停下来、视线转回他 | （复述**他自己说出的**那个意思） | 🔴 不主动判定他情绪、不说「我心疼你」 |
| 家属 / 护工在另一台手机上记了护理 | **不反应**（那是照护侧的事） | —— | 病人屏不该出现照护侧的动作 |

### 5.1 「困惑」这个表情，建议**不要做**

两个理由，一个来自文献，一个来自归因方向：

1. **它是最不可靠的表情。** 困惑是复合表情（负性 + 惊讶），而老年人本来就（a）负性表情识别能力下降，（b）**负性表情之间互相混淆**（愤怒 / 厌恶 / 悲伤三者互混；惊讶 / 恐惧互混 —— 中科院心理所 2022）。你想表达"我不太懂"，他可能读成**"它生气了"**。
2. 🔴 **更要紧的是归因方向错了。** 失语症病人**每天的挫败就是"我说不清"**。形象一露出困惑，这句话在他那里会被翻译成 **「是我不行」**。我们做的每一件事都在对抗这个结论，不能自己送上去一个反例。

**替代方案：把「我不懂」改成「我在努力」。** 两者外观接近（都是眉动 + 视线变化），但归因方向相反：

| | 他读到的意思 |
|---|---|
| 困惑脸 | 我理解不了 **你** |
| 「我在努力想」 | 我还在为 **你** 想办法 |

⇒ 所以第 3 个状态的字是「**我想一想**」，不是「我没听懂」。

### 5.2 「关心」的正确形式是"接住"，不是"心疼"

- ❌ **同情 / 心疼**：对成年病人是**俯视**——跟"哄"是同一类问题（尊严）。他会读到「你把我当小孩」。
- ✅ **认真接住**：他说出一个不适 ⇒ 形象的动作**停下来**、视线**转回他**、然后把他说的那个意思**复述出来**。信息是「**我听见了**」，不是「我可怜你」。
- 🔴 **绝不能主动触发** —— 不能"判定他难受 ⇒ 主动安慰"。这既冲撞「不自动判定情绪」的红线，也因为**误报代价不对称**：对一个刚中风的老人判错，是伤害，不是小失误。


---

## 6. 负向提示词（每张都带上）

```
no gradients, no shading, no highlights, no texture, no halftone, no lace, no frills,
no ribbons, no bows, no long hair, no whale tail, no maid outfit, no sparkles, no stars,
no exclamation marks, no speech bubbles, no text, no watermark, no drop shadow, no floor,
no extra characters, no cropped edges, no 3/4 view, no side view, no blur,
no chibi proportions, no big-head-small-body, no toddler or baby proportions,
no sad expression, no worried expression, no pitying expression, no tears
```

---

## 7. 参数

| 项 | 值 | 说明 |
|---|---|---|
| 模型 | GPT Image 2.5 | **Flare** 出草稿（快、便宜），**Sunburst** 出定稿那张（连续编辑更稳） |
| 尺寸 | **1024 × 1024**（1:1） | `AvatarView` 是方形 View，比例不对会变形 |
| 质量 | Medium 起步 → 定稿 High | |
| 参考图 | 第 1 步用 `deepseek-chibi.jpg`；第 2 步用**你自己定稿的那张设定图** | 参考图槽位最多 16 张，**一张就够**，而且整个会话一直挂着，不用每张重传 |
| 画面比例 | 别用 16:9 | 会带上大片横构图，切回正方形时被裁 |

**实测成本量级**（第三方记录，非 OpenAI 官方，当参考）：一张图约 30 秒 / 1 credit 级；6 张分开生成约 3 分钟 / 6 credits。

---

## 8. 拿到图之后怎么落到代码

1. **按块拆层**：身体 / 眼 / 嘴 / 手 / 声纹各一层，方便单独控制。
2. **颜色已经被提示词锁死成 4 个值**，矢量化时直接填，不用吸色。
3. 落 `ui/AvatarView.kt`：现在 `onDraw()` 里五个状态是靠 `blendTo()` 插值 **5 个浮点参数**实现的——
   `eyeOpen` / `eyeSize` / `gazeY` / `smile` / `listenWaves`。
   **新形象只要把同样的参数映射到新的图形上，状态机、过渡时长、生命周期一行都不用改。**
   ⚠️ 第 6 张 `ATTENTIVE` **不一定需要新的 `State`** —— 它可以用现有参数表达（`eyeOpen` 略大、`smile` 归零、`gazeY` 回中、`listenWaves` 归零）。**是否另立一个 State，等真机试过再定。**
4. 🔴 别忘那两条硬约束：**不许闪、不许催**（没有倒计时、没有闪烁、状态之间是 400 ms 平滑过渡）。

---

## 9. 这份流程里最容易翻车的地方

| 坑 | 后果 | 防法 |
|---|---|---|
| 五张图的角色大小不一致 | 代码里插值切换时角色会「跳」 | 每张都带连续性锁；出图后用同一把尺子量一下高度 |
| 顺带把蓝发 / 裙摆带出来 | 版权 + 调性双重问题 | 负向词写全；第一轮就逐张检查 |
| 图太复杂（蕾丝、渐变发色） | 矢量代码画不出来，白跑 | 只选能一笔画出来的形态再定稿 |
| 用了 16:9 | 切回方形时被裁掉边缘 | 一律 1024×1024 |
| **参考图的比例被一起抄过来** | 出来还是 Q 版，违反「avoid childish pictures」（§0.3） | 提示词里写死 REFERENCE 段「**只取风格不取比例**」；出图后用尺量头身比，**接近 1:2.5 才算过** |
