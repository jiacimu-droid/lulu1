# 单人舞步 · 资源与署名

以下三条短片段只供「与你漫游」的初始主角骨架使用，不改变角色模型和地图。
动作采用 [CMU Graphics Lab Motion Capture Database](http://mocap.cs.cmu.edu/)；
[BVH 整理与转换](https://sites.google.com/a/cgspeed.com/cgspeed/motion-capture) Bruce Hahne (cgspeed)；
VRMA 转换 Sanami [open-vrma / cmu2vrma@0.1](https://huggingface.co/datasets/Sanami/open-vrma/blob/main/LICENSE.md)。

> The data used in this project was obtained from mocap.cs.cmu.edu. The database was created with funding from NSF EIA-0196217.

| 游戏片段 | CMU 来源（逐条许可：LicenseRef-CMU-Mocap） | 转换后截取范围，30 帧/秒 |
| --- | --- | --- |
| 莎莎舞 | [60_01 · salsa dance](https://huggingface.co/datasets/Sanami/open-vrma/blob/main/cmu/60_01.motion.json) | 249 起，210 帧 |
| 现代舞 · 旋身 | [05_02 · dance - expressive arms, pirouette](https://huggingface.co/datasets/Sanami/open-vrma/blob/main/cmu/05_02.motion.json) | 75 起，193 帧 |
| 手势舞 | [143_35 · Macarena Dance](https://huggingface.co/datasets/Sanami/open-vrma/blob/main/cmu/143_35.motion.json) | 5 起，216 帧 |

[CMU 使用说明](http://mocap.cs.cmu.edu/faqs.php)：允许复制、修改和再分发，可用于游戏；
不得把动作数据本身直接出售，转换后也不例外。这里不含原始 BVH/VRMA、人物模型、原歌曲或视频。
三个离线游戏片段含重定向和手脚修正后的 20 个局部关节相对旋转、骨盆位移及各自的原创短器乐配乐。
用户从「走路 / 跑步」长按菜单选择后才读取对应一条；可不带配乐表演。
