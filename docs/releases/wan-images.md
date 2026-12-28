# Wan 生图与遮罩编辑操作手册

## 配置与计价

选择 qwen 渠道，填 DashScope 根地址，启用 images 并设置模型映射与采购折扣。无需增加视频能力。
旧版 Wan 的文生图走 text2image，编辑走 image2image。wan2.6、wan2.7 的编辑走 image-generation，
生成继续使用同步多模态。以映射后的厂商名判定。客户端仍使用平台模型名。
Imagen 遮罩使用 vertex_gemini 渠道，配置项目、地区和身份，映射 imagen-3.0-capability-001。

按张计价时设置按次单价和媒体单位 IMAGE。使用 REQUEST 会对整次成功请求计价。
Wan 任务没有可靠 Token 报告时使用 IMAGE。按 Token 计费但无可信用量的任务进入现有复核流程。
同一订单使用提交时的售价、采购折扣、尺寸倍率。按张计费只收实际交付张数，超出预留或无法确认数量进入复核。
查询重试不创建新订单。明确失败和取消释放双方预留，不产生消费流水。查询超时和未知状态保留任务供调度器重试，
后续遵循既有在途超时、复核及无计量释放政策。不要重复提交付费 POST。

## 调用示例

下列示例使用环境变量 BASE 和 KEY。draw、repair 分别映射 wan2.5-t2i-preview 和 wanx2.1-imageedit。

```bash
curl "$BASE/v1/images/generations" -H "Authorization: Bearer $KEY" \
  -H 'Content-Type: application/json' -H 'Prefer: respond-async' \
  -H 'Idempotency-Key: example-wan-001' \
  -d '{"model":"draw","prompt":"日落海湾","parameters":{"n":2,"size":"1280*720","negative_prompt":"noise"}}'

curl "$BASE/v1/images/tasks/$ID" -H "Authorization: Bearer $KEY"

curl "$BASE/v1/images/edits" -H "Authorization: Bearer $KEY" \
  -F model=repair -F prompt='将选中区域换成蓝天' \
  -F 'image=@source.png;type=image/png' -F 'mask=@mask.png;type=image/png' \
  -F 'provider_options={"strength":0.5}'
```

- 有 Prefer 头时，异步模型受理后立即回平台任务号。否则最多等待约 25 秒。
  从响应 id 或 Location 获取查询地址。同步模型仍直接返回图片。
- 仅原用户和原 Key 可查，模型授权仍需有效。客户端按 status 判断进度，
  queued 或 in_progress 时建议至少间隔 3 秒。completed 时使用 data 数组，failed、cancelled 为终态。
  expired 表示平台已不再提供结果，不改变原结算。查询返回任务状态，不承诺外部 URL 的有效期。
- 结果仅在结算成功后返回。图片任务复用 gateway_video_jobs，protocol 为 image_wan。
  原渠道、源地址摘要和 Key 固定。恢复时保留原渠道与 Key，避免切错厂商账户。
  调度器回收超过 24 小时的结果内容，保留订单证据。配置 NETONAPI_CHANNEL_KEY_ENC_KEY 时结果加密保存，
  未配置则明文入库。生产需妥善管理主密钥及备份，避免把签名链接、图片和密钥写入日志。

## 参数边界

生成可传顶层厂商字段或 provider_options 对象，编辑时用同名 JSON 表单字段。
阿里 parameters 支持嵌套 n、size、seed，计价前提升为统一字段，尺寸星号转 x。
重复字段、在 provider_options 中覆盖计费数量或原图、厂商白名单之外的选项会被拒绝。
使用 prompt 和 multipart 图片表达输入，不将任意原生 input 直接转发。

| 模型 | 调用要点 |
|---|---|
| Wanx 2.1 编辑 | 单张原图与单张 PNG mask，自动选择 description_edit_with_mask。可选 function、strength、方向扩图参数 |
| Wan 2.6、2.7 编辑 | messages 图片编辑模式，可选 thinking_mode、enable_sequential、bbox_list、color_palette。不支持原生 mask |
| Vertex Imagen 3 capability | 一张原图和一张 PNG mask，默认 EDIT_MODE_INPAINT_INSERT，可传 editMode、editConfig。遮罩按厂商语义制作，网关不反转颜色或转换透明度 |
| 豆包 | 多张按 n 设置连续生成上限，不能另设不同的 max_images。支持水印、提示词优化、格式参数 |
| MiniMax | 支持常见尺寸转比例、watermark、prompt_optimizer 和 b64_json 转 base64 |
| 智谱 | 支持 quality、watermark_enabled、user_id，兼容 image_url 和 b64_image |
| 其他 | OpenAI、Azure 继续传递 multipart 遮罩。SiliconFlow、Gemini、xAI 及其他字段见锁定 SDK 的 docs/wan-images.md |

在线可用性取决于模型版本、地区和账户权限。自动化使用本地模拟响应，没有向真实厂商发起付费任务。
