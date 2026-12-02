package com.moji.ai.ai

import com.moji.ai.data.local.TransactionEntity
import com.moji.ai.data.local.WalletEntity
import com.moji.ai.data.model.CategoryCatalog
import com.moji.ai.data.model.CategoryDef
import com.moji.ai.data.model.CurrencyCode
import com.moji.ai.data.model.CurrencyRateManager
import com.moji.ai.data.model.DedicatedFundManager
import com.moji.ai.data.model.TagCatalog
import com.moji.ai.data.model.TransactionType
import com.moji.ai.service.CaptureDebugTraceStore
import com.moji.ai.service.CategoryWalletMappingStage
import com.moji.ai.service.FieldExtractionStage
import com.moji.ai.service.ParseEngineRouteStage
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Locale
import java.util.concurrent.TimeUnit
import kotlin.math.roundToLong

@Serializable
data class AiParsedTransactionResult(
    val isValidTransaction: Boolean = false,
    val type: String = "EXPENSE",               // EXPENSE, INCOME, TRANSFER, REPAYMENT, REFUND_OFFSET
    val amount: Double = 0.0,                   // 金额（元）
    val currency: String = "CNY",               // 币种代码 CNY, USD, HKD, EUR, JPY, GBP
    val itemQuantity: Int = 1,                  // 购物商品数量
    val quantityDesc: String = "1件",           // 数量描述（如 "1件"、"2件"、"多件"）
    val category: String = "日常-其他",
    val merchant: String = "",
    val note: String = "",
    val sourceWalletId: Long? = null,
    val targetWalletId: Long? = null,
    val relatedExpenseId: Long? = null,
    val occurredAtMillis: Long? = null,         // 实际购物/交易发生时间（毫秒），从账单上的支付时间解析
    val orderKey: String = "",                  // 订单唯一 Key（优先取平台订单号，其次取商户单号）
    val transactionNo: String = "",             // 支付平台流水号 / 交易单号 / 订单号 / 转账单号
    val merchantOrderNo: String = "",           // 商户单号 / 商家订单号
    val paymentMethodRaw: String = "",          // 账单上显示的原始支付方式（如 "招商银行信用卡(3354)"、"花呗"、"医保支付"）
    val discountCents: Long = 0L,               // 混合支付中的优惠/立减/红包/医保抵扣金额（分）
    val tags: String = "",                      // 自动归类标签（如 "医保"，多标签以英文逗号分隔）
    val isPureMedicalInsurance: Boolean = false,// 是否为 100% 纯医保支付（个人现金实付为 0）
    val confidence: Float = 0.9f
)

/**
 * 医保统筹报销 vs 个人医保账户细粒度拆解结构（单位：分）
 */
data class MedicalInsuranceBreakdown(
    val poolSubsidyCents: Long = 0L,
    val personalAccountCents: Long = 0L,
    val unspecifiedMedicalCents: Long = 0L
) {
    val totalMedicalCents: Long
        get() = poolSubsidyCents + personalAccountCents + unspecifiedMedicalCents

    /** 100% 医保统筹全额报销（无任何个账/未细分医保） */
    val isPurePoolOnly: Boolean
        get() = poolSubsidyCents > 0L && personalAccountCents == 0L && unspecifiedMedicalCents == 0L

    /** 应从个人医保账户扣减的有效个账金额（显式个账 + 未细分医保差额/药店刷卡额） */
    val effectivePersonalDeductibleCents: Long
        get() = personalAccountCents + unspecifiedMedicalCents
}

/**
 * 单次识账解析推理收集器（用于调试模式下产出阶段 3 / 4 / 5 完整结构化推理证据）
 */
class AiParseTraceCollector {
    var routeStage: ParseEngineRouteStage = ParseEngineRouteStage()
    var fieldStage: FieldExtractionStage = FieldExtractionStage()
    var mappingStage: CategoryWalletMappingStage = CategoryWalletMappingStage()
}

/**
 * 核心 AI 记账大脑：
 * 1. 提取并留存【订单唯一 Key (orderKey)】、【实际购物发生时间 (occurredAtMillis，非截图时间)】、【交易金额】与【商品数量 (itemQuantity / quantityDesc)】；
 * 2. 支付账号匹配：银行卡按后 4 位 (`cardLast4`) 匹配，花呗/白条/零钱/账户余额按汉字匹配。
 */
class AiAccountingEngine(
    private val configManager: AiConfigManager? = null,
    private val merchantMemoryManager: MerchantMemoryManager? = null
) {
    private val httpClient = OkHttpClient.Builder()
        .connectTimeout(8, TimeUnit.SECONDS)
        .readTimeout(15, TimeUnit.SECONDS)
        .build()

    private val json = Json {
        ignoreUnknownKeys = true
        isLenient = true
        coerceInputValues = true
    }

    companion object {
        val POOLED_MEDICAL_LABELS = setOf(
            "医保统筹", "统筹支付", "统筹基金", "统筹基金支付",
            "基本医疗统筹", "大病统筹", "公务员补助", "医疗救助"
        )
        val PERSONAL_MEDICAL_LABELS = setOf(
            "医保个账", "个账支付", "医保个人账户", "个人账户支付",
            "历年账户", "当年账户", "家庭共济"
        )
        val SUMMARY_MEDICAL_LABELS = setOf(
            "医保支付", "医保基金", "医疗保险支付"
        )
        val MEDICAL_INSURANCE_SIGNALS = (SUMMARY_MEDICAL_LABELS + POOLED_MEDICAL_LABELS + PERSONAL_MEDICAL_LABELS).toList()

        private val AMOUNT_OR_POINTS_MERCHANT_NOISE_REGEX = Regex(
            """^[+-−]?(?:支出|收入|付款|收款)?\s*(?:¥|￥)?\s*\d+(?:\.\d+)?\s*(?:元|角|分|积分|笔|件|折)$"""
        )

        private val STATUS_WITH_AMOUNT_NOISE_REGEX = Regex(
            """^(?:支付成功|付款成功|交易成功|扣款成功|收款成功|转账成功|退款成功|已支付|已付款|已扣款|已收款|已退款|待支付|实付款?|应付款?|合计|总计|支出金额|收入金额|付款金额|收款金额|退款金额|支出|收入|消费|付款|收款)\s*[:：]?\s*[+-−]?\s*(?:¥|￥|RMB|CNY|USD|EUR|HKD|JPY)?\s*\d+(?:,\d{3})*(?:\.\d{1,2})?\s*(?:元|人民币)?$""",
            RegexOption.IGNORE_CASE
        )

        private val REWARD_POINTS_NOISE_REGEX = Regex(
            """^(?:立即领取|点击领取|去领取|可领|再领|赠送|奖励|返还)\s*\d*(?:\.\d+)?\s*(?:积分|金币|京豆|里程|元|红包).*$"""
        )

        private val CROSS_DEVICE_RELAY_PREFIX_REGEX = Regex(
            """(?:^|(?<=\|))\s*来自\s*(?:iPhone|iPad|Mac)\s*(?:[•·\-—:：]\s*|\s+(?=\|)|$)""",
            RegexOption.IGNORE_CASE
        )

        private val RECEIVED_REFUND_REGEX = Regex(
            """(?<!未|没|商家|卖家)收到(?!货|商品|包裹|快件|物品|退货)(?![^\n|，。；;]{0,20}(?:支持|可享|不满意|验货|寄回))[^\n|，。；;]{0,20}退款"""
        )

        private val PROMO_COUPON_ISSUED_REGEX = Regex(
            """(?:奖品|礼券|优惠券|代金券|满减券|打车券|立减金|消费券|出行券|神券|体验金|福利|权益)[^\n]{0,28}(?:已发放|发放成功|已经?到账|待领取|快来领取|免费领取|0元领取|去领取)"""
        )

        private val PROMO_REDPACKET_LURE_REGEX = Regex(
            """红包[^\n]{0,18}(?:已经?到账|到账啦|待领取|已发放)[^\n]{0,20}(?:快来|快去|打开|看看|使用|下单|领取)"""
        )

        private val PROMO_FIRST_TAP_REWARD_REGEX = Regex(
            """首笔[^\n，。]{0,14}奖\s*\d+(?:\.\d+)?\s*元"""
        )

        internal fun isPromoOrNotificationSentenceNoise(candidate: String): Boolean {
            val clean = candidate.trim()
            if (clean.isEmpty()) return true
            if (STATUS_WITH_AMOUNT_NOISE_REGEX.matches(clean)) return true
            if (clean.equals("来自", ignoreCase = true) ||
                clean.startsWith("来自 iPhone", ignoreCase = true) ||
                clean.startsWith("来自iPhone", ignoreCase = true) ||
                clean.startsWith("来自 iPad", ignoreCase = true) ||
                clean.startsWith("来自iPad", ignoreCase = true)
            ) {
                return true
            }
            if (clean.startsWith("信用卡通知") ||
                clean.startsWith("动账通知") ||
                clean.startsWith("交易提醒") ||
                clean.startsWith("退款提醒")
            ) {
                return true
            }
            if (Regex("""^(?:你|您)(?:有一笔|收到一笔|已收款|已成功|尾号|的?账户|的?信用卡|的?储蓄卡).*""").matches(clean)) {
                return true
            }
            if (clean.contains("有一笔") && (
                    clean.contains("支出") ||
                        clean.contains("收入") ||
                        clean.contains("退款") ||
                        clean.contains("入账") ||
                        clean.contains("交易")
                    )
            ) {
                return true
            }
            if (RECEIVED_REFUND_REGEX.containsMatchIn(clean)) return true
            if (clean.contains("你已收款") ||
                clean.contains("资金已存入零钱") ||
                clean.contains("已存入你的零钱")
            ) {
                return true
            }
            if (clean.contains("待领取") ||
                clean.contains("点击领取") ||
                clean.contains("立即领取") ||
                clean.contains("去领取") ||
                clean.contains("免费领") ||
                clean.contains("0元领") ||
                clean.contains("快来打开") ||
                clean.contains("支付宝积分") ||
                clean.contains("给商家送福利")
            ) {
                return true
            }
            if (Regex("""(?:你有|您有|送你|恭喜获得|获赠)[^\n|]{0,24}(?:券|红包|立减金|积分|福利)""").containsMatchIn(clean)) {
                return true
            }
            return false
        }

        fun isMedicalInsuranceWallet(wallet: WalletEntity): Boolean =
            DedicatedFundManager.isMedicalInsuranceWallet(wallet)

        private val MED_PREFIX_TAG_REGEX = Regex("""\[AI_[A-Z0-9_]+\s*\|[^\]]+\]:\s*""")
        private val MED_SPLIT_CUR_DOT_REGEX = Regex("""(¥|￥)\s*\|?\s*(\d{1,7})\s*\|\s*(\.\d{1,2})""")
        private val MED_SPLIT_CUR_DOT2_REGEX = Regex("""(¥|￥)\s*\|?\s*(\d{1,7})\.\s*\|\s*(\d{1,2})""")
        private val MED_SPLIT_NUM_DOT_REGEX = Regex("""(\d{1,7})\s*\|\s*(\.\d{1,2})(?=\s|\||$)""")
        private val MED_SPLIT_NUM_DOT2_REGEX = Regex("""(\d{1,7})\.\s*\|\s*(\d{1,2})(?=\s|\||$)""")
        private val MED_SPLIT_CUR_NUM_REGEX = Regex("""(¥|￥)\s*\|\s*(\d{1,7}(?:\.\d{1,2})?)""")
        private val MED_AMOUNT_VAL_REGEX = Regex(
            """^(?:[-+−]\s*)?(?:¥|￥|RMB|CNY)?\s*(?:[-+−]\s*)?([0-9]{1,3}(?:,[0-9]{3})*(?:\.[0-9]{1,2})?|[0-9]{1,6}(?:\.[0-9]{1,2})?)\s*元?$"""
        )

        private fun buildInlineMedicalRegex(labels: Set<String>): Regex {
            val labelPattern = labels.sortedByDescending { it.length }.joinToString("|") { Regex.escape(it) }
            // 强制尾边界 (?!\d|[-/年:]) 防止把 "医保支付 | 2026-11-19" 或 "医保支付 | 420000123456" 误识别为金额
            return Regex(
                """($labelPattern)\s*(?:[:：,，\s]|\|)*\s*(?:[-−+]\s*)?(?:¥|￥|RMB|CNY)?\s*(?:[-−+]\s*)?([0-9]{1,3}(?:,[0-9]{3})*(?:\.[0-9]{1,2})?|[0-9]{1,6}(?:\.[0-9]{1,2})?)(?!\d|[-/年:])\s*元?"""
            )
        }

        private val POOLED_MEDICAL_INLINE_REGEX = buildInlineMedicalRegex(POOLED_MEDICAL_LABELS)
        private val PERSONAL_MEDICAL_INLINE_REGEX = buildInlineMedicalRegex(PERSONAL_MEDICAL_LABELS)
        private val SUMMARY_MEDICAL_INLINE_REGEX = buildInlineMedicalRegex(SUMMARY_MEDICAL_LABELS)

        /**
         * 从原始账单文本或节点列表中提取「统筹 / 个账 / 未细分医保」结构化金额，并严格去重（同时存在总标签与细项时仅取正差额）。
         */
        fun extractMedicalBreakdown(
            rawText: String,
            preSplitTokens: List<String>? = null
        ): MedicalInsuranceBreakdown {
            if (MEDICAL_INSURANCE_SIGNALS.none { rawText.contains(it) }) {
                return MedicalInsuranceBreakdown()
            }
            val cleanedText = stripEcommerceRecommendationFooter(rawText)
                .replace(MED_PREFIX_TAG_REGEX, "")
                .replace(MED_SPLIT_CUR_DOT_REGEX, "$1$2$3")
                .replace(MED_SPLIT_CUR_DOT2_REGEX, "$1$2.$3")
                .replace(MED_SPLIT_NUM_DOT_REGEX, "$1$2")
                .replace(MED_SPLIT_NUM_DOT2_REGEX, "$1.$2")
                .replace(MED_SPLIT_CUR_NUM_REGEX, "$1$2")
                .trim()
            val tokens = preSplitTokens ?: cleanedText
                .split("|", "\n")
                .map { it.trim() }
                .filter { it.isNotEmpty() && it != "---" }

            fun findLabelCents(labels: Set<String>, inlineRegex: Regex): Long {
                var sum = 0L
                val matchedLabels = mutableSetOf<String>()
                for (i in tokens.indices) {
                    val tk = tokens[i].trim().trimEnd(':', '：')
                    if (tk in labels && matchedLabels.add(tk)) {
                        val nextRaw = tokens.getOrNull(i + 1)?.trim().orEmpty()
                        val num = MED_AMOUNT_VAL_REGEX.matchEntire(nextRaw)
                            ?.groupValues?.getOrNull(1)
                            ?.replace(",", "")
                            ?.toDoubleOrNull()
                        if (num != null && num > 0.0 && num < 500000.0) {
                            sum += (num * 100.0).roundToLong()
                        }
                    }
                }
                if (sum > 0L) return sum
                val inlineMatchedLabels = mutableSetOf<String>()
                for (m in inlineRegex.findAll(cleanedText)) {
                    val matchedLabel = m.groupValues[1]
                    if (!inlineMatchedLabels.add(matchedLabel)) continue
                    val v = m.groupValues[2].replace(",", "").toDoubleOrNull() ?: continue
                    if (v > 0.0 && v < 500000.0) {
                        sum += (v * 100.0).roundToLong()
                    }
                }
                return sum
            }

            val poolCents = findLabelCents(POOLED_MEDICAL_LABELS, POOLED_MEDICAL_INLINE_REGEX)
            val personalCents = findLabelCents(PERSONAL_MEDICAL_LABELS, PERSONAL_MEDICAL_INLINE_REGEX)
            val summaryCents = findLabelCents(SUMMARY_MEDICAL_LABELS, SUMMARY_MEDICAL_INLINE_REGEX)
            val subSum = poolCents + personalCents
            val unspecifiedCents = if (subSum > 0L) {
                (summaryCents - subSum).coerceAtLeast(0L)
            } else {
                summaryCents
            }
            return MedicalInsuranceBreakdown(
                poolSubsidyCents = poolCents,
                personalAccountCents = personalCents,
                unspecifiedMedicalCents = unspecifiedCents
            )
        }

        private val KNOWN_FIELD_LABELS = setOf(
            "返回", "关闭", "更多", "完成", "主页", "联系", "账单详情", "交易详情", "服务详情", "订单详情",
            "返回商家", "返回商户", "返回应用", "完成付款", "付款完成", "回首页", "继续购物",
            "点击给商家对账", "给商家对账", "出示给商家",
            "当前状态", "交易状态", "订单状态", "支付成功", "付款成功", "交易成功", "拼单成功", "待发货", "待收货", "已签收",
            "对方已收钱", "已收钱", "已存入零钱", "已转账", "退款成功", "已全额退款", "已退款", "已退单", "退款到账", "退款通知", "退款入账",
            "消费撤销", "交易冲正", "冲正", "交易关闭", "交易已关闭",
            "商品", "商品说明", "转账说明", "收款方备注", "留言", "备注",
            "商户名称", "商户全称", "收款方", "收款方全称", "对方账户", "收单机构",
            "支付方式", "付款方式", "收款方式", "扣款方式", "退款方式", "退回方式", "转入账户", "配送方式", "配送服务",
            "医保支付", "医保统筹", "医保个账", "医保个人账户", "医保基金", "统筹支付", "统筹基金", "统筹基金支付",
            "基本医疗统筹", "大病统筹", "公务员补助", "医疗救助", "个账支付", "个人账户支付", "历年账户", "当年账户", "家庭共济", "医疗保险支付",
            "发票类型", "发票信息", "不开发票", "电子普通发票", "交易快照", "商品快照", "收起",
            "支付时间", "付款时间", "转账时间", "收款时间", "创建时间", "到账时间", "退款时间", "下单时间", "拼单时间", "成交时间", "发货时间",
            "交易单号", "商户单号", "转账单号", "订单号码", "订单号", "商家订单号", "商户订单号", "交易流水号", "流水号", "订单编号", "支付宝交易号", "快递单号",
            "商品总价", "商品总额", "商品金额", "商品小计", "小计", "订单总价", "订单金额", "原价", "总价",
            "实付", "实付款", "实付金额", "实扣", "实扣金额", "实际支付", "应付总额", "合计实付", "退款金额", "退回金额",
            "店铺优惠", "平台优惠", "百亿补贴", "官方立减", "百次立减", "随机立减", "笔笔立减", "支付立减", "银行卡立减", "碰一下立减",
            "支付优惠", "优惠券", "红包抵扣", "京豆抵扣", "共减", "已优惠", "优惠金额", "运费",
            "账单服务", "对订单有疑惑", "对此订单有疑问", "定位到此交易", "在此商户的交易",
            "申请退款", "再来一单", "查看往来记录", "投诉", "常见问题", "全部账单", "复制",
            "添加", "请选择", "开关", "计入收支", "标签", "账单分类", "账单管理",
            "我的消费图鉴", "进入小程序", "联系商家", "联系客服", "拨打电话", "AA收款", "申请电子回单", "申请电子凭证",
            "支付奖励", "立即领取", "查看详情", "为您推荐", "查看订单", "去商城逛逛"
        )

        private val GENERIC_MERCHANT_BLACKLIST = setOf(
            "微信支付", "微信", "支付宝", "云闪付", "招商银行", "工商银行", "建设银行",
            "中国银行", "农业银行", "交通银行", "邮储银行", "平安银行", "浦发银行", "中信银行",
            "兴业银行", "民生银行", "光大银行", "华夏银行", "广发银行", "北京银行", "上海银行",
            "花呗", "蚂蚁花呗", "余额宝", "账户余额", "支付宝余额", "零钱", "微信零钱", "零钱通",
            "白条", "京东白条", "美团月付", "抖音月付", "信用购", "先用后付",
            "账单详情", "交易详情", "订单详情", "支付成功",
            "付款成功", "交易成功", "转账成功", "收款成功", "还款成功", "提现已发起", "拼单成功", "交易关闭", "交易已关闭",
            "待发货", "待收货", "已签收", "已完成", "买家已付款", "卖家已发货",
            "退款成功", "已全额退款", "已退款", "已退单", "退款到账", "退款通知", "退款入账", "退货",
            "消费撤销", "交易冲正", "冲正", "交易提醒", "掌上生活", "动账通知", "动账提醒",
            "扣款成功", "代付成功", "当前状态", "交易状态", "订单状态",
            "医保支付", "医保统筹", "医保个账", "医保个人账户", "医保基金", "统筹支付", "统筹基金", "统筹基金支付",
            "基本医疗统筹", "大病统筹", "公务员补助", "医疗救助", "个账支付", "个人账户支付", "历年账户", "当年账户", "家庭共济", "医疗保险支付",
            "返回", "完成", "关闭", "返回商家", "返回商户", "返回应用", "完成付款", "付款完成",
            "点击给商家对账", "给商家对账", "出示给商家",
            "更多", "回首页", "主页", "会员", "服务", "客服", "公众号", "服务号", "小程序",
            "联系", "留言", "个人", "商户", "消费", "支出", "收入", "来自", "来自iPhone", "来自 iPhone", "亲~", "亲",
            "短信", "信息", "新消息", "系统短信", "手机短信",
            "信用卡通知", "你已收款", "资金已存入零钱", "你已收款，资金已存入零钱",
            "二维码收款", "扫二维码付款", "浮窗", "退出星标", "搜索", "设置", "复制",
            "消息盒子", "最近消息", "全部账单", "服务详情", "账单管理", "账单分类",
            "商品总价", "商品总额", "商品金额", "订单总价", "订单金额", "原价", "总价",
            "实付款", "实付", "店铺优惠", "平台优惠", "百亿补贴", "百次立减", "随机立减", "笔笔立减", "支付立减", "银行卡立减", "碰一下立减", "运费",
            "我的消费图鉴", "添加", "请选择", "开关", "联系商家", "联系客服", "申请售后", "加入购物车",
            "查看订单", "去商城逛逛", "主要消费项目包括", "主要消费项目包括："
        )

        private val txNoRegex = Regex(
            """(?:交易单号|转账单号|订单号码|订单号|订单编号|支付宝交易号|交易流水号|流水号)\s*(?:\||[:：])?\s*([0-9A-Za-z_-]{10,44})"""
        )
        private val merchantOrderNoRegex = Regex(
            """(?:商户单号|商家订单号|商户订单号)\s*(?:\||[:：])?\s*([0-9A-Za-z_-]{8,44})"""
        )
        private val fullDatePatterns = listOf(
            "yyyy-MM-dd HH:mm:ss",
            "yyyy-MM-dd HH:mm",
            "yyyy年MM月dd日 HH:mm:ss",
            "yyyy年MM月dd日 HH:mm",
            "yyyy年M月d日 HH:mm:ss",
            "yyyy年M月d日 HH:mm",
            "yyyy/MM/dd HH:mm:ss",
            "yyyy/MM/dd HH:mm"
        )

        private val ecommerceFooterMarkers = listOf(
            "| 精选好货",
            "| 猜你喜欢",
            "| 相似商品",
            "| 相似推荐",
            "| 为你推荐",
            "| 相关推荐",
            "| 大家都在买",
            "| 你可能还喜欢",
            "| 500x9999%3E",
            "立即评价 | 再次拼单",
            "确认收货 | 查看物流 | 再次拼单",
            "再次拼单 | 查看物流 | 更多",
            "再次拼单 | 更多",
            "去商城逛逛",
            "订单报销",
            "你有订单可报销",
            "月月可抢立减券",
            "| 新人价",
            "新人价 |",
            "| 店铺销量",
            "| 直播中，"
        )

        private val MONTHLY_STATEMENT_SUMMARY_REGEX = Regex(
            """\d{1,2}月\d{1,2}日\s*[-至~—]\s*\d{1,2}月\d{1,2}日\s*(?:共消费|累计消费|合计消费|总消费)"""
        )

        private val WECHAT_GENUINE_PAYMENT_SIGNALS = listOf(
            "微信支付", "微信收款", "服务通知", "已支付", "付款金额", "收款到账",
            "二维码收款", "扫二维码付款", "[转账]", "向你转账", "请你确认收款",
            "你已收款", "资金已存入零钱", "已收钱", "对方已收钱", "已存入零钱", "零钱提现", "提现",
            "退款", "退货", "已退单", "已退款", "退款到账", "退款通知", "冲正", "消费撤销",
            "交易单号", "转账单号", "商户单号", "当前状态", "交易详情", "账单详情",
            "支付成功", "付款成功", "扣款成功", "转账成功", "收款成功"
        )

        private val NON_REFUND_SAFEGUARD_OR_BUTTON_REGEX = Regex(
            """(?:(?:\d+天|[一二三四五六七八九十百]+天)(?:无理由|免费|可)?|无理由|免费)退[货款换](?:[，,、/\s]*(?:退款|退货|换货))*|退货包运费(?:保障中|已失效)?|退换?货运费险|退货险|退[货换]无忧|(?:免费|预约)?上门退货|(?:闪电|极速|安心|免举证)退[货款]|随时退(?:款|单)?|过期(?:自动)?退(?:款)?|(?:支持|不支持|不可|无法|拒绝|申请|发起|可享|享)(?:\d+天)?(?:无理由)?(?:退货退款|退货|退款|退单)|退货(?:保障|政策|规则|说明|须知|服务|流程|指南)|退[款换货]/售后|退货/退款|AA收款|发起AA"""
        )

        private val WATERFALL_PRICE_BADGE_REGEX = Regex(
            """(?:\|\s*)?(?:¥|￥)\s*(?:\|\s*)?\d{1,6}(?:\s*\|\s*\.\d{1,2}|\.\s*\|\s*\d{1,2}|\.\d{1,2})?\s*\|\s*(?:新人价|券后价|秒杀价|限时价|尝鲜价|折后价|已售\d|店铺销量)"""
        )

        /**
         * 识别非实时交易通知（如运营商月结话费汇总短信、微信群/好友营销促销文案等）：
         * 命中时直接拦截，严禁误记为消费流水。
         */
        fun isNonTransactionNotificationOrPromo(
            rawText: String,
            sourceAppPackage: String = "",
            captureMode: String = ""
        ): Boolean {
            val text = rawText.trim()
            if (text.isEmpty()) return true

            // 0. 未结算信用卡「预授权」及「预授权撤销」默认静默拦截（排除「预授权完成」真实结算扣款，OP-1）
            val textWithoutSettledPreAuth = text.replace("预授权完成", " ")
            if (textWithoutSettledPreAuth.contains("预授权")) {
                return true
            }

            // 1. 运营商/信用卡月度汇总账单通知（如 10086「【话费账单】...您10月01日-10月31日共消费11.00元。主要消费项目包括：...」）
            if (text.contains("【话费账单】") ||
                text.contains("【月度账单】") ||
                text.contains("【电子账单】") ||
                text.contains("主要消费项目包括") ||
                text.contains("套餐及固定费") ||
                text.contains("月度账单汇总") ||
                text.contains("最低还款额") ||
                MONTHLY_STATEMENT_SUMMARY_REGEX.containsMatchIn(text)
            ) {
                return true
            }

            // 2. 微信群/好友促销广告文案（如「双十一限定福利来袭...名额有限，只限20个名额，已转账为准」）
            val hasExplicitOrderOrTxNo = text.contains("交易单号") ||
                text.contains("转账单号") ||
                text.contains("订单编号") ||
                text.contains("订单号码") ||
                text.contains("订单号") ||
                text.contains("商户单号") ||
                text.contains("商家订单号") ||
                text.contains("商户订单号") ||
                text.contains("支付宝交易号") ||
                text.contains("交易流水号")
            if (!hasExplicitOrderOrTxNo && (
                    text.contains("已转账为准") ||
                        text.contains("以转账为准") ||
                        text.contains("名额有限") ||
                        text.contains("限定福利来袭") ||
                        (text.contains("免费送") && text.contains("[表情]"))
                    )
            ) {
                return true
            }

            // 2b. 发券/奖品/红包到账诱导/活动福利通知硬拦截（AC-4：仅在无真实已完成扣款/退款/收款强信号时拦截，避免误杀附带领券横幅的真实账单）
            val hasStructuredOrderPaidAndTime = (text.contains("实付款") || text.contains("实付")) &&
                (text.contains("下单时间") || text.contains("支付时间") || text.contains("付款时间"))
            val hasGenuineCompletedTxSignal = hasExplicitOrderOrTxNo ||
                hasStructuredOrderPaidAndTime ||
                Regex("""(?:你|您)有一笔\s*[0-9]+(?:\.[0-9]{1,2})?\s*元的?(?:支出|收入|退款|入账)""").containsMatchIn(text) ||
                RECEIVED_REFUND_REGEX.containsMatchIn(text) ||
                text.contains("发生退款") ||
                text.contains("支付成功") ||
                text.contains("付款成功") ||
                text.contains("交易成功") ||
                text.contains("扣款成功") ||
                text.contains("转账成功") ||
                text.contains("收款成功") ||
                text.contains("拼单成功") ||
                text.contains("代付成功") ||
                text.contains("还款成功") ||
                text.contains("已支付") ||
                text.contains("已付款") ||
                text.contains("你已收款") ||
                text.contains("对方已收钱") ||
                text.contains("已收钱") ||
                text.contains("资金已存入零钱") ||
                text.contains("已存入零钱") ||
                text.contains("退款成功") ||
                text.contains("已全额退款") ||
                text.contains("已退款") ||
                text.contains("退款到账") ||
                text.contains("退款入账") ||
                text.contains("退款通知") ||
                text.contains("已退单") ||
                text.contains("消费撤销") ||
                text.contains("交易冲正") ||
                text.contains("预授权完成") ||
                Regex("""(?:尾号|账户)\s*\d{4}.*?(?:消费|支出|扣款|退货|退款|冲正|入账|转出|自动还款)""").containsMatchIn(text)
            if (!hasGenuineCompletedTxSignal) {
                if (PROMO_COUPON_ISSUED_REGEX.containsMatchIn(text) ||
                    PROMO_REDPACKET_LURE_REGEX.containsMatchIn(text) ||
                    PROMO_FIRST_TAP_REWARD_REGEX.containsMatchIn(text) ||
                    text.contains("给商家送福利") ||
                    text.contains("0元领取") ||
                    text.contains("先去0元") ||
                    (text.contains("打车券") && text.contains("已发放")) ||
                    (text.contains("红包") && (text.contains("快来打开") || text.contains("快去使用") || text.contains("快来领取")))
                ) {
                    return true
                }
            }

            // 3. 微信通知栏普通好友/群聊消息（非「微信支付 / 微信收款助手 / 服务通知」且无任何标准动账锚点）
            val isNotificationChannel = captureMode == "AI_NOTIFICATION" ||
                text.contains("[AI_NOTIFICATION")
            val isWechatNotification = (sourceAppPackage == "com.tencent.mm" || text.contains("com.tencent.mm")) &&
                isNotificationChannel
            if (isWechatNotification &&
                !hasExplicitOrderOrTxNo &&
                WECHAT_GENUINE_PAYMENT_SIGNALS.none { text.contains(it) }
            ) {
                return true
            }

            return false
        }

        /**
         * 截断电商订单详情页底部的「精选好货 / 猜你喜欢 / 相似推荐」商品瀑布流，
         * 防止底部推荐商品的价格（如 ¥75、¥19.1、¥259.9）和标签（立减112元、先用后付）污染当前订单。
         */
        fun stripEcommerceRecommendationFooter(rawText: String): String {
            val segments = rawText.split(Regex("""(?=\[AI_[A-Z0-9_]+\s*\|)""")).filter { it.isNotBlank() }
            if (segments.size > 1) {
                return segments.joinToString(" | ") { stripEcommerceRecommendationFooterSingle(it) }
            }
            return stripEcommerceRecommendationFooterSingle(rawText)
        }

        private fun stripEcommerceRecommendationFooterSingle(rawText: String): String {
            // 先排除抖音支付完成页“你有订单可报销...订单实付¥69.9”里的伪“实付”干扰计算 minCutIndex
            val sanitizedForCut = rawText.replace("订单实付", "报销参考价")
            val minCutIndex = listOf(
                sanitizedForCut.indexOf("订单编号"),
                sanitizedForCut.indexOf("交易单号"),
                sanitizedForCut.indexOf("实付款"),
                sanitizedForCut.indexOf("实付"),
                sanitizedForCut.indexOf("应付款"),
                sanitizedForCut.indexOf("应付金额"),
                sanitizedForCut.indexOf("商品总额"),
                sanitizedForCut.indexOf("下单时间")
            ).filter { it >= 0 }.maxOrNull() ?: 0

            var cutPos = rawText.length
            WATERFALL_PRICE_BADGE_REGEX.find(rawText, startIndex = minCutIndex)?.let { m ->
                if (m.range.first in 1 until cutPos) {
                    cutPos = m.range.first
                }
            }
            for (marker in ecommerceFooterMarkers) {
                val idx = rawText.indexOf(marker, startIndex = minCutIndex)
                if (idx in 1 until cutPos) {
                    cutPos = idx
                }
            }
            return if (cutPos < rawText.length) rawText.substring(0, cutPos).trim() else rawText
        }

        /**
         * 判断采集文本中是否包含明确的支付/交易/下单时间（如 `2026-11-08 14:54:50`、`2026年11月08日 14:54:50`、`26年11月08日20:12`、`昨天 21:18`、`11-05 20:23`）。
         * 没有任何时间的页面（如仅显示“支付成功 + 商户 + 金额 + 完成”的过渡页）一律不予入账。
         */
        fun hasExplicitOccurredTime(
            text: String,
            referenceMillis: Long = System.currentTimeMillis()
        ): Boolean = extractOccurredTimeMillis(text = text, referenceMillis = referenceMillis) != null

        private val LOGISTICS_TRACE_REGEX = Regex("""物流轨迹[:：][^|]*""")
        private val CN_TIME_UNIT_REGEX = Regex("""(\d{1,2})时(\d{1,2})分(?:(\d{1,2})秒)?""")
        private val TRAILING_COLON_REGEX = Regex(""":(?=\s|$)""")
        private val SPLIT_DATE_PIPE_TIME_REGEX = Regex("""(20\d{2}[-年/]\d{1,2}[-月/]\d{1,2}日?)\s*\|\s*(\d{1,2}:\d{2}(?::\d{2})?)""")
        private val SHORT_YEAR_CN_DATE_TIME_REGEX = Regex("""(?<!\d)(2\d)年(\d{1,2}月\d{1,2}日)\s*(\d{1,2}:\d{2}(?::\d{2})?)""")
        private val COMPACT_CN_DATE_TIME_REGEX = Regex("""(20\d{2}年\d{1,2}月\d{1,2}日)(\d{1,2}:\d{2}(?::\d{2})?)""")
        private val FULL_DATE_TIME_REGEX = Regex("""(20\d{2}[-年/]\d{1,2}[-月/]\d{1,2}日?\s+\d{1,2}:\d{2}(?::\d{2})?)""")
        private val RELATIVE_DAY_TIME_REGEX = Regex("""(今天|昨天|前天)\s*(\d{1,2}):(\d{2})(?::(\d{2}))?""")
        private val MONTH_DAY_TIME_REGEX = Regex("""(?<!\d)(?:(\d{1,2})月(\d{1,2})日\s*|(\d{1,2})-(\d{1,2})\s+)(\d{1,2}):(\d{2})(?::(\d{2}))?""")
        private val DAY_ONLY_BANK_TIME_REGEX = Regex("""(?<!月|\d)(\d{1,2})日\s*(\d{1,2}):(\d{2})(?::(\d{2}))?""")

        /**
         * 从账单文本提取「实际购物/交易发生时间（毫秒）」：
         * 支持 `2026-11-06 21:18:53`、`2026年11月5日 18:24:25`、`26年11月08日20:12`、`2026年11月01日 15时56分23秒`、`昨天 21:18`、`11-05 20:23`、`18日12时28分`、`02日18:05` 等格式。
         * 注意：
         * 1. 自动剔除「物流轨迹：... 时间：...」中的快递签收时间，防止把快递签收时间误当成下单时间；
         * 2. 严禁使用当前截图时间或订单号前缀伪造时间，无明确时间时返回 `null`。
         */
        fun extractOccurredTimeMillis(
            text: String,
            referenceMillis: Long = System.currentTimeMillis(),
            @Suppress("UNUSED_PARAMETER") orderKey: String = ""
        ): Long? {
            val textWithoutLogistics = text.replace(LOGISTICS_TRACE_REGEX, " ")
            val timeUnitNormalized = textWithoutLogistics
                .replace(CN_TIME_UNIT_REGEX) { m ->
                    val hh = m.groupValues[1]
                    val mm = m.groupValues[2]
                    val ss = m.groupValues[3].ifEmpty { "00" }
                    "$hh:$mm:$ss"
                }
            val normalized = timeUnitNormalized
                .replace(":|", "00|")
                .replace(TRAILING_COLON_REGEX, ":00")
                .replace(SHORT_YEAR_CN_DATE_TIME_REGEX, "20$1年$2 $3")
                .replace(SPLIT_DATE_PIPE_TIME_REGEX, "$1 $2")
                .replace(COMPACT_CN_DATE_TIME_REGEX, "$1 $2")
            FULL_DATE_TIME_REGEX.find(normalized)?.groupValues?.getOrNull(1)?.trim()?.let { rawDate ->
                for (pattern in fullDatePatterns) {
                    val parsed = runCatching {
                        SimpleDateFormat(pattern, Locale.CHINA).apply { isLenient = false }.parse(rawDate)?.time
                    }.getOrNull()
                    if (parsed != null) return parsed
                }
            }

            RELATIVE_DAY_TIME_REGEX.find(timeUnitNormalized)?.let { m ->
                val dayWord = m.groupValues[1]
                val hour = m.groupValues[2].toIntOrNull() ?: return@let
                val minute = m.groupValues[3].toIntOrNull() ?: return@let
                val second = m.groupValues[4].toIntOrNull() ?: 0
                val cal = Calendar.getInstance().apply {
                    timeInMillis = referenceMillis
                    when (dayWord) {
                        "昨天" -> add(Calendar.DAY_OF_YEAR, -1)
                        "前天" -> add(Calendar.DAY_OF_YEAR, -2)
                    }
                    set(Calendar.HOUR_OF_DAY, hour)
                    set(Calendar.MINUTE, minute)
                    set(Calendar.SECOND, second)
                    set(Calendar.MILLISECOND, 0)
                }
                return cal.timeInMillis
            }

            MONTH_DAY_TIME_REGEX.find(timeUnitNormalized)?.let { m ->
                val monthStr = m.groupValues[1].ifBlank { m.groupValues[3] }
                val dayStr = m.groupValues[2].ifBlank { m.groupValues[4] }
                val month = (monthStr.toIntOrNull() ?: return@let) - 1
                val day = dayStr.toIntOrNull() ?: return@let
                val hour = m.groupValues[5].toIntOrNull() ?: return@let
                val minute = m.groupValues[6].toIntOrNull() ?: return@let
                val second = m.groupValues[7].toIntOrNull() ?: 0
                if (month in 0..11 && day in 1..31 && hour in 0..23 && minute in 0..59 && second in 0..59) {
                    val parsedMillis = runCatching {
                        val cal = Calendar.getInstance().apply {
                            timeInMillis = referenceMillis
                            isLenient = false
                            set(Calendar.MONTH, month)
                            set(Calendar.DAY_OF_MONTH, day)
                            set(Calendar.HOUR_OF_DAY, hour)
                            set(Calendar.MINUTE, minute)
                            set(Calendar.SECOND, second)
                            set(Calendar.MILLISECOND, 0)
                        }
                        var millis = cal.timeInMillis
                        if (millis > referenceMillis + 86_400_000L) {
                            cal.isLenient = true
                            cal.add(Calendar.YEAR, -1)
                            millis = cal.timeInMillis
                        }
                        millis
                    }.getOrNull()
                    if (parsedMillis != null) return parsedMillis
                }
            }

            DAY_ONLY_BANK_TIME_REGEX.find(timeUnitNormalized)?.let { m ->
                val day = m.groupValues[1].toIntOrNull() ?: return@let
                val hour = m.groupValues[2].toIntOrNull() ?: return@let
                val minute = m.groupValues[3].toIntOrNull() ?: return@let
                val second = m.groupValues[4].toIntOrNull() ?: 0
                if (day in 1..31 && hour in 0..23 && minute in 0..59 && second in 0..59) {
                    val sameMonthMillis = runCatching {
                        Calendar.getInstance().apply {
                            timeInMillis = referenceMillis
                            isLenient = false
                            set(Calendar.DAY_OF_MONTH, day)
                            set(Calendar.HOUR_OF_DAY, hour)
                            set(Calendar.MINUTE, minute)
                            set(Calendar.SECOND, second)
                            set(Calendar.MILLISECOND, 0)
                        }.timeInMillis
                    }.getOrNull()
                    if (sameMonthMillis != null && sameMonthMillis <= referenceMillis + 12 * 3_600_000L) {
                        return sameMonthMillis
                    }
                    val prevMonthMillis = runCatching {
                        Calendar.getInstance().apply {
                            timeInMillis = referenceMillis
                            set(Calendar.DAY_OF_MONTH, 1)
                            add(Calendar.MONTH, -1)
                            isLenient = false
                            set(Calendar.DAY_OF_MONTH, day)
                            set(Calendar.HOUR_OF_DAY, hour)
                            set(Calendar.MINUTE, minute)
                            set(Calendar.SECOND, second)
                            set(Calendar.MILLISECOND, 0)
                        }.timeInMillis
                    }.getOrNull()
                    if (prevMonthMillis != null) return prevMonthMillis
                }
            }

            return null
        }
    }

    suspend fun parseCapturedText(
        rawText: String,
        sourceAppPackage: String,
        captureMode: String,
        wallets: List<WalletEntity>,
        recentExpenses: List<TransactionEntity>,
        capturedAtMillis: Long = System.currentTimeMillis(),
        traceCollector: AiParseTraceCollector? = null
    ): TransactionEntity? = withContext(Dispatchers.IO) {
        if (isNonTransactionNotificationOrPromo(rawText, sourceAppPackage, captureMode)) {
            traceCollector?.let { tc ->
                tc.routeStage = ParseEngineRouteStage(
                    routeSelected = "SKIPPED_PROMO_OR_STATEMENT",
                    fallbackOrSkipReason = "命中月度汇总账单或群发营销广告过滤规则"
                )
                tc.fieldStage = FieldExtractionStage(
                    directionType = "IGNORED",
                    amountRuleBranch = "前置非实时动账规则拦截"
                )
            }
            return@withContext null
        }
        val config = configManager?.getConfig() ?: AiConfig(
            provider = AiProviderType.OPENAI_COMPATIBLE,
            baseUrl = "",
            apiKey = "",
            modelName = "",
            enableAccessibilityCapture = true,
            enableNotificationCapture = true,
            enableHeuristicFallback = true
        )

        val localTrace = if (traceCollector != null) AiParseTraceCollector() else null
        val localFallback = localSmartFallbackParse(
            rawText = rawText,
            sourceAppPackage = sourceAppPackage,
            wallets = wallets,
            recentExpenses = recentExpenses,
            referenceMillis = capturedAtMillis,
            captureMode = captureMode,
            traceCollector = localTrace
        )

        // 对于无障碍/OCR 结构化账单详情页与专用收银台完成页，若本地高智商解析器已高置信度提取出金额与字段，直接 0 延迟返回，避免网络请求拖慢流体云弹出速度
        val shouldSkipNetworkForFastScreenCapture = localFallback != null &&
            localFallback.isValidTransaction &&
            localFallback.amount > 0.0 &&
            (captureMode == "AI_ACCESSIBILITY" ||
                captureMode == "AI_OCR" ||
                captureMode == "AI_LIVE_CASHIER" ||
                captureMode == "AI_MERGED")

        val canCallLlm = !shouldSkipNetworkForFastScreenCapture && (
            config.apiKey.isNotBlank() || config.allowsEmptyApiKey()
            )
        var llmErrorMsg = ""
        var llmLatencyMs = 0L
        val rawEndpointForTrace = when (config.provider) {
            AiProviderType.OPENAI_COMPATIBLE -> {
                if (config.baseUrl.isNotBlank()) config.baseUrl.trimEnd('/') + "/chat/completions" else ""
            }
            AiProviderType.GEMINI_OFFICIAL -> {
                val base = config.baseUrl.trimEnd('/').ifBlank { "https://generativelanguage.googleapis.com/v1beta" }
                "$base/models/${config.modelName.trim()}:generateContent"
            }
        }
        val maskedEndpoint = CaptureDebugTraceStore.redactSecrets(
            rawEndpointForTrace,
            listOf(config.apiKey)
        )

        val parsed: AiParsedTransactionResult? = if (canCallLlm) {
            val startNs = System.nanoTime()
            val callRes = runCatching {
                when (config.provider) {
                    AiProviderType.OPENAI_COMPATIBLE -> callOpenAiCompatibleApi(config, rawText, sourceAppPackage, wallets, recentExpenses)
                    AiProviderType.GEMINI_OFFICIAL -> callGeminiApi(config, rawText, sourceAppPackage, wallets, recentExpenses)
                }
            }
            llmLatencyMs = (System.nanoTime() - startNs) / 1_000_000L
            callRes.onFailure { err ->
                llmErrorMsg = "${err.javaClass.simpleName}: ${err.message.orEmpty().take(120)}"
            }
            val llmObj = callRes.getOrNull()
            if (llmObj == null && llmErrorMsg.isBlank()) {
                llmErrorMsg = "LLM 返回为空或非有效 JSON 响应"
            }
            llmObj
        } else {
            null
        }

        val finalResult = parsed ?: if (config.enableHeuristicFallback) {
            localFallback
        } else {
            null
        }

        if (traceCollector != null) {
            if (localTrace != null) {
                traceCollector.fieldStage = localTrace.fieldStage
                traceCollector.mappingStage = localTrace.mappingStage
            }
            traceCollector.routeStage = when {
                parsed != null -> ParseEngineRouteStage(
                    routeSelected = "LLM_ONLINE",
                    provider = config.provider.name,
                    modelName = config.modelName,
                    maskedEndpoint = maskedEndpoint,
                    latencyMs = llmLatencyMs,
                    llmResponseSummary = "valid=${parsed.isValidTransaction}, type=${parsed.type}, amt=${parsed.amount}, cat=${parsed.category}, mch=${parsed.merchant}"
                )
                shouldSkipNetworkForFastScreenCapture -> ParseEngineRouteStage(
                    routeSelected = "LOCAL_FAST_PATH",
                    provider = "LOCAL_HEURISTIC",
                    modelName = "localSmartFallbackParse",
                    maskedEndpoint = maskedEndpoint,
                    latencyMs = 0L,
                    fallbackOrSkipReason = "结构化屏幕帧本地已高置信度命中(${captureMode})，0ms 直通免网络阻塞"
                )
                canCallLlm -> ParseEngineRouteStage(
                    routeSelected = "LOCAL_FALLBACK_ON_ERROR",
                    provider = config.provider.name,
                    modelName = config.modelName,
                    maskedEndpoint = maskedEndpoint,
                    latencyMs = llmLatencyMs,
                    fallbackOrSkipReason = "在线大模型调用回退本地引擎：$llmErrorMsg"
                )
                else -> ParseEngineRouteStage(
                    routeSelected = "LOCAL_FALLBACK_NO_KEY",
                    provider = "LOCAL_HEURISTIC",
                    modelName = "localSmartFallbackParse",
                    maskedEndpoint = "",
                    latencyMs = 0L,
                    fallbackOrSkipReason = "未配置在线大模型 API Key，启用本地高智商规则与加权语义引擎"
                )
            }
        }

        if (finalResult == null ||
            !finalResult.isValidTransaction ||
            !finalResult.amount.isFinite() ||
            finalResult.amount <= 0.0 ||
            finalResult.amount > 10_000_000.0
        ) {
            if (traceCollector != null && traceCollector.fieldStage.directionType.isBlank()) {
                traceCollector.fieldStage = traceCollector.fieldStage.copy(
                    directionType = "IGNORED",
                    amountRuleBranch = traceCollector.fieldStage.amountRuleBranch.ifBlank { "未提取到有效金额或判定非真实动账" }
                )
            }
            return@withContext null
        }

        val txType = runCatching { TransactionType.valueOf(finalResult.type.uppercase()) }
            .getOrDefault(TransactionType.EXPENSE)
        val currencyCode = CurrencyCode.fromCode(finalResult.currency)
        val effectiveRate = CurrencyRateManager.getEffectiveRateToCny(currencyCode)
        val amountCents = (finalResult.amount * 100.0).roundToLong()
        val amountCnyCents = (amountCents * effectiveRate).roundToLong()

        val resolvedTxNo = finalResult.transactionNo.ifBlank { localFallback?.transactionNo.orEmpty() }
        val resolvedMerchantNo = finalResult.merchantOrderNo.ifBlank { localFallback?.merchantOrderNo.orEmpty() }
        val resolvedOrderKey = finalResult.orderKey
            .ifBlank { resolvedTxNo }
            .ifBlank { resolvedMerchantNo }
        val resolvedPayMethod = finalResult.paymentMethodRaw.ifBlank { localFallback?.paymentMethodRaw.orEmpty() }
        // 严禁把屏幕/截图采集时间冒充为历史账单支付时间；仅实时系统通知（自带 postTime）、专用收银台即时完成页（AI_LIVE_CASHIER）与演练沙盒允许回退到采集时刻
        val resolvedOccurredAt = extractOccurredTimeMillis(rawText, capturedAtMillis)
            ?: localFallback?.occurredAtMillis
            ?: finalResult.occurredAtMillis
            ?: capturedAtMillis.takeIf {
                captureMode == "AI_NOTIFICATION" ||
                    captureMode == "AI_SANDBOX" ||
                    captureMode == "AI_LIVE_CASHIER" ||
                    rawText.contains("[AI_LIVE_CASHIER")
            }
            ?: return@withContext null

        val resolvedQuantity = if (finalResult.itemQuantity > 1) {
            finalResult.itemQuantity
        } else {
            localFallback?.itemQuantity ?: 1
        }
        val resolvedQuantityDesc = if (finalResult.quantityDesc.isNotBlank() && finalResult.quantityDesc != "1件") {
            finalResult.quantityDesc
        } else {
            localFallback?.quantityDesc ?: "1件"
        }

        val validWalletIds = wallets.mapTo(hashSetOf()) { it.id }
        val validExpenseIds = recentExpenses.mapTo(hashSetOf()) { it.id }
        val rawResolvedSourceWalletId = (finalResult.sourceWalletId?.takeIf { it in validWalletIds })
            ?: (localFallback?.sourceWalletId?.takeIf { it in validWalletIds })
        val isPureMedicalBill = finalResult.isPureMedicalInsurance ||
            (localFallback?.isPureMedicalInsurance == true) ||
            localFallback?.paymentMethodRaw == "医保支付" ||
            resolvedPayMethod == "医保支付"
        val normalizedPayMethod = if (isPureMedicalBill) "医保支付" else resolvedPayMethod
        val medBreakdownInRaw = extractMedicalBreakdown(rawText)
        val isPurePoolOnlyBill = isPureMedicalBill && medBreakdownInRaw.isPurePoolOnly
        val isMixedMedicalSelfPayBill = !isPureMedicalBill && medBreakdownInRaw.totalMedicalCents > 0L
        val resolvedSourceWalletId = when {
            isPurePoolOnlyBill -> null
            isPureMedicalBill && rawResolvedSourceWalletId != null -> {
                val candidateWallet = wallets.firstOrNull { it.id == rawResolvedSourceWalletId }
                if (candidateWallet != null && isMedicalInsuranceWallet(candidateWallet)) rawResolvedSourceWalletId else null
            }
            isMixedMedicalSelfPayBill && rawResolvedSourceWalletId != null -> {
                val candidateWallet = wallets.firstOrNull { it.id == rawResolvedSourceWalletId }
                if (candidateWallet != null && isMedicalInsuranceWallet(candidateWallet)) null else rawResolvedSourceWalletId
            }
            else -> rawResolvedSourceWalletId
        }
        val resolvedTargetWalletId = (finalResult.targetWalletId?.takeIf { it in validWalletIds })
            ?: (localFallback?.targetWalletId?.takeIf { it in validWalletIds })
        val resolvedRelatedExpenseId = if (txType == TransactionType.REFUND_OFFSET) {
            finalResult.relatedExpenseId?.takeIf { it in validExpenseIds }
                ?: localFallback?.relatedExpenseId?.takeIf { it in validExpenseIds }
        } else {
            null
        }
        val resolvedDiscountCents = maxOf(finalResult.discountCents, localFallback?.discountCents ?: 0L)
        val resolvedTags = TagCatalog.joinTags(
            TagCatalog.parseTags(finalResult.tags) + TagCatalog.parseTags(localFallback?.tags.orEmpty())
        )
        // 在线 LLM 通知解析路径若未输出结构化医保前缀，保留本地解析器的结构化医保拆解前缀，确保四维统计与后续多帧融合口径一致
        val resolvedNote = if (
            medBreakdownInRaw.totalMedicalCents > 0L &&
            localFallback != null &&
            !DedicatedFundManager.parseStructuredMedicalNote(finalResult.note).hasExplicitBreakdown &&
            DedicatedFundManager.parseStructuredMedicalNote(localFallback.note).hasExplicitBreakdown
        ) {
            localFallback.note
        } else {
            finalResult.note
        }

        val dedupKey = when {
            resolvedOrderKey.isNotBlank() -> "KEY:${resolvedOrderKey}_$amountCents"
            else -> "TIME:${resolvedOccurredAt / 1000L}_$amountCents"
        }

        val finalCategoryName = finalResult.category.ifBlank { defaultCategoryForType(txType) }
        if (traceCollector != null) {
            val activeWalletId = resolvedSourceWalletId ?: resolvedTargetWalletId
            val activeWalletObj = wallets.firstOrNull { it.id == activeWalletId }
            val activeWalletDisplay = activeWalletObj?.let { w ->
                if (!w.cardLast4.isNullOrBlank()) "${w.name}(${w.cardLast4})" else w.name
            }.orEmpty()

            if (parsed != null) {
                traceCollector.fieldStage = traceCollector.fieldStage.copy(
                    actualPaidCents = amountCents,
                    discountCents = resolvedDiscountCents,
                    directionType = txType.name,
                    linkedExpenseId = resolvedRelatedExpenseId,
                    merchantSummary = traceCollector.fieldStage.merchantSummary.ifBlank { "LLM提取商户(${finalResult.merchant})" },
                    orderNoSummary = traceCollector.fieldStage.orderNoSummary.ifBlank {
                        "orderKey=${resolvedOrderKey.ifBlank { "无" }}, txNo=${resolvedTxNo.ifBlank { "无" }}, mchNo=${resolvedMerchantNo.ifBlank { "无" }}"
                    }
                )
                traceCollector.mappingStage = traceCollector.mappingStage.copy(
                    finalCategory = finalCategoryName,
                    categoryDecisionSource = "LLM_DIRECT",
                    weightedConfidence = finalResult.confidence,
                    finalWalletId = activeWalletId,
                    finalWalletName = activeWalletDisplay,
                    walletMatchBasis = traceCollector.mappingStage.walletMatchBasis.ifBlank {
                        if (activeWalletId != null) "LLM/本地联合绑定账户($activeWalletDisplay)" else "未命中已建档账户安全挂空"
                    }
                )
            } else {
                traceCollector.fieldStage = traceCollector.fieldStage.copy(
                    actualPaidCents = amountCents,
                    discountCents = resolvedDiscountCents,
                    directionType = txType.name,
                    linkedExpenseId = resolvedRelatedExpenseId
                )
                traceCollector.mappingStage = traceCollector.mappingStage.copy(
                    finalCategory = finalCategoryName,
                    finalWalletId = activeWalletId,
                    finalWalletName = activeWalletDisplay
                )
            }
        }

        TransactionEntity(
            type = txType,
            amountCents = amountCents,
            currency = currencyCode.name,
            exchangeRateToCny = effectiveRate,
            amountCnyCents = amountCnyCents,
            discountCents = resolvedDiscountCents,
            itemQuantity = resolvedQuantity,
            quantityDesc = resolvedQuantityDesc,
            category = finalResult.category.ifBlank { defaultCategoryForType(txType) },
            merchant = finalResult.merchant,
            note = resolvedNote,
            tags = resolvedTags,
            sourceWalletId = resolvedSourceWalletId,
            targetWalletId = resolvedTargetWalletId,
            relatedTransactionId = resolvedRelatedExpenseId,
            timestamp = resolvedOccurredAt,
            capturedAtMillis = capturedAtMillis,
            orderKey = resolvedOrderKey,
            transactionNo = resolvedTxNo,
            merchantOrderNo = resolvedMerchantNo,
            paymentMethodRaw = normalizedPayMethod,
            dedupFingerprint = dedupKey,
            captureSource = captureMode,
            rawCapturedText = rawText.take(1500),
            aiConfidence = finalResult.confidence,
            updatedAtMillis = capturedAtMillis
        )
    }

    /**
     * 支付账号精准匹配引擎：
     * 1. 银行卡（信用卡/储蓄卡）：根据后 4 位（如 `(3354)`、`尾号8848`）匹配 `wallet.cardLast4`；
     * 2. 医保卡 / 花呗 / 白条 / 微信零钱 / 账户余额 / 余额宝：按汉字名称与 `aliases` 匹配；
     * 3. 未命中任何明确支付方式或钱包标识时一律返回 `null`（不关联账户），严禁按来源 App 强行猜测兜底。
     */
    fun matchWalletForPayment(
        payMethodRaw: String,
        fullText: String,
        sourceAppPackage: String,
        wallets: List<WalletEntity>,
        preferCredit: Boolean? = null
    ): WalletEntity? = matchWalletWithReason(
        payMethodRaw = payMethodRaw,
        fullText = fullText,
        sourceAppPackage = sourceAppPackage,
        wallets = wallets,
        preferCredit = preferCredit
    ).first

    fun matchWalletWithReason(
        payMethodRaw: String,
        fullText: String,
        sourceAppPackage: String,
        wallets: List<WalletEntity>,
        preferCredit: Boolean? = null
    ): Pair<WalletEntity?, String> {
        val explicitCardLast4Pattern = Regex(
            """(?:[(（]\s*(?:[^\d)）]{1,12}\s*)?(\d{4})\s*[)）]|(?:尾号|后4位|后四位|卡号|(?:储蓄卡|借记卡|信用卡)\s*)\s*(\d{4})(?!\d))"""
        )
        val genericPlatformAliases = setOf("支付宝", "alipay", "微信", "wechat", "微信支付")
        val prioritizedScopes = buildList {
            if (payMethodRaw.isNotBlank()) add(payMethodRaw to true)
            if (fullText.isNotBlank()) {
                val cleanedFull = fullText
                    .replace("支付宝交易号", "交易号")
                    .replace("微信支付单号", "交易号")
                add(cleanedFull to false)
            }
        }

        for ((scopeText, isExplicitPayField) in prioritizedScopes) {
            val scopeTag = if (isExplicitPayField) "支付方式字段" else "正文扫描"
            val extractedLast4List = explicitCardLast4Pattern.findAll(scopeText)
                .map { it.groupValues[1].ifEmpty { it.groupValues[2] } }
                .filter { it.isNotEmpty() }
                .distinct()
                .toList()

            for (last4 in extractedLast4List) {
                val last4Candidates = wallets.filter { w ->
                    val walletLast4 = w.cardLast4?.trim()
                        ?: Regex("""(\d{4})""").find(w.name)?.groupValues?.getOrNull(1)
                    walletLast4 == last4 && (preferCredit == null || w.type.isLiability == preferCredit)
                }
                if (last4Candidates.size == 1) {
                    val hit = last4Candidates.first()
                    return hit to "卡尾号精确匹配($scopeTag:$last4 -> ${hit.name})"
                } else if (last4Candidates.size > 1) {
                    val disambiguated = last4Candidates.firstOrNull { w ->
                        (scopeText.contains("信用卡") && w.type.isLiability) ||
                            ((scopeText.contains("储蓄卡") || scopeText.contains("借记卡")) && !w.type.isLiability) ||
                            scopeText.contains(w.name.take(4))
                    } ?: last4Candidates.first()
                    return disambiguated to "卡尾号+卡种消歧匹配($scopeTag:$last4 -> ${disambiguated.name})"
                }
            }

            // 若显式支付方式已明确给出银行卡 4 位尾号（如 `建设银行储蓄卡(9988)`），但当前钱包库中不存在该尾号账户：
            // 严禁继续往下误匹配无尾号的通用储蓄卡/信用卡或其他银行卡，直接安全挂空返回 null（不关联账户）
            if (isExplicitPayField && extractedLast4List.isNotEmpty() && preferCredit == null) {
                return null to "显式卡尾号(${extractedLast4List.joinToString("/")})未建档，按安全挂空规则返回不关联账户"
            }

            val directLast4Candidates = wallets.filter { w ->
                val l4 = w.cardLast4?.trim()
                !l4.isNullOrBlank() &&
                    !l4.startsWith("202") &&
                    Regex("""(?<!\d)${Regex.escape(l4)}(?!\d)""").containsMatchIn(scopeText) &&
                    (preferCredit == null || w.type.isLiability == preferCredit)
            }
            if (directLast4Candidates.isNotEmpty()) {
                val hit = directLast4Candidates.firstOrNull { w ->
                    (scopeText.contains("信用卡") && w.type.isLiability) ||
                        ((scopeText.contains("储蓄卡") || scopeText.contains("借记卡")) && !w.type.isLiability) ||
                        scopeText.contains(w.name.take(2))
                } ?: directLast4Candidates.first()
                return hit to "已建档卡尾号正文命中($scopeTag:${hit.cardLast4} -> ${hit.name})"
            }

            val wechatKeywords = if (isExplicitPayField) {
                listOf("零钱", "零钱通", "微信零钱", "微信支付")
            } else {
                listOf("零钱", "零钱通", "微信零钱")
            }
            val chineseKeywordOrder = listOf(
                "医保" to listOf("医保", "医保卡", "医保账户", "医保个人账户", "社保", "社保卡"),
                "花呗" to listOf("花呗", "蚂蚁花呗", "信用购", "抖音月付", "美团月付", "先用后付"),
                "白条" to listOf("白条", "京东白条"),
                "零钱" to wechatKeywords,
                "余额" to listOf("余额宝", "账户余额", "个人余额", "支付宝余额", "多多支付", "抖音支付", "京东支付")
            )
            for ((groupKey, keywords) in chineseKeywordOrder) {
                val hitKw = keywords.firstOrNull { scopeText.contains(it) }
                if (hitKw != null) {
                    wallets.firstOrNull { w ->
                        val matchesGroup = if (groupKey == "医保") {
                            isMedicalInsuranceWallet(w)
                        } else {
                            val walletTokens = listOf(w.name, w.subTypeLabel) +
                                w.aliases.split(",", "，").map { it.trim() }.filter { it.isNotEmpty() }
                            keywords.any { kw -> walletTokens.any { wt -> wt.contains(kw) || kw.contains(wt) } }
                        }
                        matchesGroup && (preferCredit == null || w.type.isLiability == preferCredit)
                    }?.let { hitWallet ->
                        return hitWallet to "支付方式关键词命中($scopeTag:$hitKw -> ${hitWallet.name})"
                    }

                    // 若显式支付方式明确为花呗/白条/月付等信用产品，但用户未建对应信用账户，禁止回退误扣支付宝/微信余额
                    if (isExplicitPayField && (groupKey == "花呗" || groupKey == "白条") && preferCredit == null) {
                        return null to "显式信用支付词($hitKw)未建对应信用账户，安全挂空"
                    }
                }
            }

            val scoredWallets = wallets
                .filter { preferCredit == null || it.type.isLiability == preferCredit }
                .mapNotNull { w ->
                    val names = (listOf(w.name) + w.aliases.split(",", "，").map { it.trim() })
                        .filter { token ->
                            token.length >= 2 &&
                                !token.all { ch -> ch.isDigit() } &&
                                (isExplicitPayField || token.lowercase(Locale.ROOT) !in genericPlatformAliases)
                        }
                    val bestToken = names.filter { scopeText.contains(it, ignoreCase = true) }
                        .maxByOrNull { it.length }
                    if (bestToken != null) Triple(w, bestToken.length, bestToken) else null
                }
                .sortedByDescending { it.second }

            if (scoredWallets.isNotEmpty()) {
                val top = scoredWallets.first()
                return top.first to "账户名称/别名匹配($scopeTag:${top.third} -> ${top.first.name})"
            }
        }

        return null to if (payMethodRaw.isBlank()) {
            "未提供支付方式且未见银行卡尾号，安全挂空(不关联账户)"
        } else {
            "支付方式($payMethodRaw)未匹配任何已建档账户，安全挂空(不关联账户)"
        }
    }

    /**
     * 提取商品购物数量（如 `"盒马 港式花胶鸡 1.5kg等多件"` -> `(2, "多件")`；`"生椰拿铁 x2"` -> `(2, "2件")`）
     */
    fun extractItemQuantity(goodsValue: String, fullText: String): Pair<Int, String> {
        val target = if (goodsValue.isNotBlank()) goodsValue else fullText
        Regex("""(?:共|总计|合计|数量[:：\s]*)\s*(\d{1,3})\s*(件|份|杯|个|箱|袋|瓶|本|双|单)?""").find(target)?.let { m ->
            val count = m.groupValues[1].toIntOrNull() ?: 1
            val unit = m.groupValues[2].ifBlank { "件" }
            if (count in 1..999) return count to "${count}$unit"
        }
        Regex("""[x×*]\s*(\d{1,2})(?!\d|\.)""").find(target)?.let { m ->
            val count = m.groupValues[1].toIntOrNull() ?: 1
            if (count in 1..99) return count to "${count}件"
        }
        if (target.contains("等多件") || target.contains("多件")) {
            return 2 to "多件"
        }
        return 1 to "1件"
    }

    private fun buildSystemPrompt(
        wallets: List<WalletEntity>,
        recentExpenses: List<TransactionEntity>
    ): String {
        val walletDesc = wallets.joinToString("\n") { w ->
            "- ID=${w.id}, 名称=\"${w.name}\", 类型=${w.type.name}, 币种=${w.currency}, 卡号尾号=${w.cardLast4 ?: "无"}, 别名=[${w.aliases}]"
        }
        val recentDesc = if (recentExpenses.isEmpty()) {
            "暂无近期支出记录"
        } else {
            recentExpenses.joinToString("\n") { tx ->
                val netYuan = (tx.amountCnyCents - tx.refundedAmountCents) / 100.0
                "- 账单ID=${tx.id}, 商户=\"${tx.merchant}\", 分类=\"${tx.category}\", 金额=${netYuan}元, 备注=\"${tx.note}\""
            }
        }
        val memoryDesc = merchantMemoryManager?.memoriesFlow?.value?.take(25)?.joinToString("\n") { m ->
            "- 商户包含\"${m.merchantKeyword}\" -> 优先分类=\"${m.category}\", 常用钱包ID=${m.preferredWalletId ?: "自动"}"
        }.orEmpty().ifBlank { "暂无历史商户偏好" }
        fun List<CategoryDef>.formatPromptCatalog(): String = joinToString("；") { cat ->
            if (cat.subCategories.isEmpty()) {
                cat.name
            } else {
                "${cat.name}(${cat.subCategories.joinToString("/") { "${cat.name}-${it.name}" }})"
            }
        }
        val expenseCategoryDesc = CategoryCatalog.expenseCategories.formatPromptCatalog()
        val incomeCategoryDesc = CategoryCatalog.incomeCategories.formatPromptCatalog()

        return """
你是一个专业的安卓全自动记账 AI 引擎。请分析用户手机通知栏、无障碍节点或截屏 OCR 抓取到的原始文本，判断是否为真实的已发生资金变动事件，并严格输出 JSON 对象。

【当前用户的钱包列表】：
$walletDesc

【当前可用的支出分类目录（优先输出“一级-二级”或一级分类名）】：
$expenseCategoryDesc

【当前可用的收入分类目录】：
$incomeCategoryDesc

【支付账号与医保账单规则】：
- 如果是银行卡（储蓄卡/信用卡），优先根据后 4 位卡号尾号（如 3354、8848）匹配对应钱包 ID；
- 如果是花呗、白条、零钱、账户余额/余额宝、医保卡，根据汉字名称或别名匹配对应钱包 ID；
- 若账单未提供明确支付方式且未命中卡号尾号，必须将 `sourceWalletId` 返回为 `null`（不关联账户），严禁按来源 App 强行猜测花呗或其他账户；
- 若账单包含 `医保支付` / `医保统筹` / `医保个账` 等医保结算明细，请在 `tags` 中填入 `"医保"`：纯医保支付（顶部自费 `0.00`）以医保支付金额作为 `amount`，`paymentMethodRaw` 填 `"医保支付"`，仅匹配名称/别名含 `医保` 或 `社保` 的钱包，否则 `sourceWalletId` 填 `null`；医保 + 个人自费混合支付则以个人自费实付金额作为 `amount`，医保支付金额计入 `discountCents`（单位：分）。

【用户历史商户记忆偏好（若商户命中，100%优先使用该分类）】：
$memoryDesc

【近期可冲抵的消费账单列表（用于匹配退款、报销或朋友AA收款）】：
$recentDesc

【输出 JSON 结构要求】：
{
  "isValidTransaction": true,
  "type": "EXPENSE | INCOME | TRANSFER | REPAYMENT | REFUND_OFFSET",
  "amount": 28.50,
  "currency": "CNY | USD | HKD | EUR | JPY | GBP",
  "itemQuantity": 1,
  "quantityDesc": "1件",
  "category": "分类名称",
  "merchant": "商户或交易对方名称",
  "note": "商品或交易简短摘要",
  "sourceWalletId": 1,
  "targetWalletId": null,
  "relatedExpenseId": null,
  "orderKey": "订单唯一ID（优先取交易单号/订单号，其次商户单号）",
  "transactionNo": "交易单号/订单号/转账单号",
  "merchantOrderNo": "商户单号/商家订单号",
  "paymentMethodRaw": "原始支付方式文本（如 招商银行信用卡(3354)、花呗、医保支付）",
  "discountCents": 0,
  "tags": "",
  "confidence": 0.95
}
如果文本只是验证码、广告促销、物流提醒、账单列表页或待确认付款的收银台页面，请返回 {"isValidTransaction": false}。
        """.trimIndent()
    }

    private fun callOpenAiCompatibleApi(
        config: AiConfig,
        rawText: String,
        sourceAppPackage: String,
        wallets: List<WalletEntity>,
        recentExpenses: List<TransactionEntity>
    ): AiParsedTransactionResult? {
        val endpoint = config.baseUrl.trimEnd('/') + "/chat/completions"
        val requestJson = buildJsonObject {
            put("model", config.modelName)
            put("temperature", 0.1)
            put("response_format", buildJsonObject { put("type", "json_object") })
            put("messages", buildJsonArray {
                add(buildJsonObject {
                    put("role", "system")
                    put("content", buildSystemPrompt(wallets, recentExpenses))
                })
                add(buildJsonObject {
                    put("role", "user")
                    put("content", "来源应用包名: $sourceAppPackage\n捕获到的文本内容:\n$rawText")
                })
            })
        }

        val reqBuilder = Request.Builder()
            .url(endpoint)
            .post(requestJson.toString().toRequestBody("application/json; charset=utf-8".toMediaType()))
        if (config.apiKey.isNotBlank()) {
            reqBuilder.addHeader("Authorization", "Bearer ${config.apiKey}")
        }

        httpClient.newCall(reqBuilder.build()).execute().use { response ->
            if (!response.isSuccessful) return null
            val bodyStr = response.body?.string() ?: return null
            val root = json.parseToJsonElement(bodyStr).jsonObject
            val content = root["choices"]?.jsonArray?.firstOrNull()
                ?.jsonObject?.get("message")?.jsonObject?.get("content")?.jsonPrimitive?.content
                ?: return null
            return parseCleanJsonResult(content)
        }
    }

    private fun callGeminiApi(
        config: AiConfig,
        rawText: String,
        sourceAppPackage: String,
        wallets: List<WalletEntity>,
        recentExpenses: List<TransactionEntity>
    ): AiParsedTransactionResult? {
        val base = config.baseUrl.trimEnd('/').ifBlank { "https://generativelanguage.googleapis.com/v1beta" }
        val safeModelName = java.net.URLEncoder.encode(config.modelName.trim(), "UTF-8")
        val endpoint = "$base/models/$safeModelName:generateContent"

        val requestJson = buildJsonObject {
            put("systemInstruction", buildJsonObject {
                put("parts", buildJsonArray {
                    add(buildJsonObject { put("text", buildSystemPrompt(wallets, recentExpenses)) })
                })
            })
            put("contents", buildJsonArray {
                add(buildJsonObject {
                    put("role", "user")
                    put("parts", buildJsonArray {
                        add(buildJsonObject {
                            put("text", "来源应用包名: $sourceAppPackage\n捕获到的文本内容:\n$rawText")
                        })
                    })
                })
            })
            put("generationConfig", buildJsonObject {
                put("temperature", 0.1)
                put("responseMimeType", "application/json")
            })
        }

        val request = Request.Builder()
            .url(endpoint)
            .apply {
                if (config.apiKey.isNotBlank()) {
                    addHeader("x-goog-api-key", config.apiKey)
                }
            }
            .post(requestJson.toString().toRequestBody("application/json; charset=utf-8".toMediaType()))
            .build()

        httpClient.newCall(request).execute().use { response ->
            if (!response.isSuccessful) return null
            val bodyStr = response.body?.string() ?: return null
            val root = json.parseToJsonElement(bodyStr).jsonObject
            val content = root["candidates"]?.jsonArray?.firstOrNull()
                ?.jsonObject?.get("content")?.jsonObject?.get("parts")?.jsonArray?.firstOrNull()
                ?.jsonObject?.get("text")?.jsonPrimitive?.content
                ?: return null
            return parseCleanJsonResult(content)
        }
    }

    private fun parseCleanJsonResult(rawContent: String): AiParsedTransactionResult? {
        val cleaned = rawContent.trim()
            .removePrefix("```json")
            .removePrefix("```")
            .removeSuffix("```")
            .trim()
        return runCatching { json.decodeFromString<AiParsedTransactionResult>(cleaned) }.getOrNull()
    }

    /**
     * 内置高智商本地语义解析器：
     * 提取【订单唯一 Key】、【实际购物发生时间】、【金额】、【商品数量】与【支付账号】。
     */
    fun localSmartFallbackParse(
        rawText: String,
        sourceAppPackage: String,
        wallets: List<WalletEntity>,
        recentExpenses: List<TransactionEntity>,
        referenceMillis: Long = System.currentTimeMillis(),
        captureMode: String = "",
        traceCollector: AiParseTraceCollector? = null
    ): AiParsedTransactionResult? {
        if (isNonTransactionNotificationOrPromo(rawText, sourceAppPackage, captureMode)) {
            traceCollector?.let { tc ->
                tc.fieldStage = FieldExtractionStage(
                    directionType = "IGNORED",
                    amountRuleBranch = "非实时动账通知或营销广告拦截"
                )
            }
            return null
        }
        // 1. 先截断拼多多/京东/淘宝底部推荐商品瀑布流，修复端侧 OCR 常见形近字，再合并拆分金额（如 "¥ | 29 | .90"、"¥29 | .90"、"¥ | 29. | 90" -> "¥29.90"）
        val strippedText = stripEcommerceRecommendationFooter(rawText)
            .replace(Regex("""\[AI_[A-Z0-9_]+\s*\|[^\]]+\]:\s*"""), "")
            .replace(CROSS_DEVICE_RELAY_PREFIX_REGEX, " ")
            .replace("订单蝙号", "订单编号")
            .replace("订单编亏", "订单编号")
            .replace("支付万式", "支付方式")
            .replace("付款万式", "付款方式")
            .replace("微倌支付", "微信支付")
            .replace(Regex("""(¥|￥)\s*\|?\s*(\d{1,7})\s*\|\s*(\.\d{1,2})"""), "$1$2$3")
            .replace(Regex("""(¥|￥)\s*\|?\s*(\d{1,7})\.\s*\|\s*(\d{1,2})"""), "$1$2.$3")
            .replace(Regex("""(\d{1,7})\s*\|\s*(\.\d{1,2})(?=\s|\||$)"""), "$1$2")
            .replace(Regex("""(\d{1,7})\.\s*\|\s*(\d{1,2})(?=\s|\||$)"""), "$1.$2")
            .replace(Regex("""(¥|￥)\s*\|\s*(\d{1,7}(?:\.\d{1,2})?)"""), "$1$2")
            .trim()
        val isNotificationChannel = captureMode == "AI_NOTIFICATION" ||
            rawText.contains("[AI_NOTIFICATION")
        if (strippedText.contains("验证码") ||
            strippedText.contains("确认付款") ||
            strippedText.contains("立即付款") ||
            strippedText.contains("立即支付") ||
            strippedText.contains("提交订单") ||
            strippedText.contains("确认订单") ||
            strippedText.contains("请输入支付密码") ||
            strippedText.contains("交易关闭") ||
            strippedText.contains("交易已关闭") ||
            strippedText.contains("订单已关闭") ||
            strippedText.contains("订单已取消") ||
            (!isNotificationChannel && CaptureWindowGuard.hasClosedCancelledOrRefundPendingState(strippedText)) ||
            (strippedText.contains("设置") && !strippedText.contains("支付") && !strippedText.contains("账单") && !strippedText.contains("订单") && !strippedText.contains("元"))
        ) {
            return null
        }

        val tokens = strippedText
            .split("|", "\n")
            .map { it.trim() }
            .filter { it.isNotEmpty() && it != "---" }

        fun findValueAfterLabel(vararg labels: String): String? {
            for (i in tokens.indices) {
                val tk = tokens[i]
                for (lb in labels) {
                    if (tk.equals(lb, ignoreCase = true)) {
                        val next = tokens.getOrNull(i + 1)?.trim()
                        if (!next.isNullOrBlank() && next !in KNOWN_FIELD_LABELS) {
                            return next
                        }
                    } else if (tk.startsWith("$lb:") || tk.startsWith("$lb：")) {
                        val inlineVal = tk.substringAfter(lb).trimStart(':', '：', ' ').trim()
                        if (inlineVal.isNotBlank()) return inlineVal
                    }
                }
            }
            return null
        }

        val statusValue = findValueAfterLabel("当前状态", "交易状态", "订单状态").orEmpty()
        val explicitGoodsValue = findValueAfterLabel("商品", "商品说明", "转账说明", "转账备注", "收款方备注", "理由", "留言", "备注")
            ?.takeIf {
                it != "添加" &&
                    it != "请选择" &&
                    !it.startsWith("使用记账本") &&
                    !isPromoOrNotificationSentenceNoise(it)
            }
            .orEmpty()
        val merchantFieldVal = findValueAfterLabel("商户名称", "商户全称", "收款方", "收款方全称", "对方账户", "服务详情", "店铺名称").orEmpty()
        val combinedPayMethod = run {
            val payLabels = setOf("支付方式", "付款方式", "收款方式", "扣款方式", "退款方式", "退回方式", "转入账户")
            val payMethodTailStopWords = setOf(
                "复制", "完成", "关闭", "返回", "返回商家", "返回商户", "返回应用",
                "完成付款", "付款完成", "点击给商家对账", "给商家对账", "出示给商家", "查看订单", "回首页"
            )
            var found = ""
            for (i in tokens.indices) {
                val tk = tokens[i]
                if (payLabels.any { tk.equals(it, ignoreCase = true) }) {
                    val parts = mutableListOf<String>()
                    for (j in (i + 1) until minOf(tokens.size, i + 6)) {
                        val nextTk = tokens[j].trim().trimEnd('>', '＞', 'へ', '、', 'v', 'V').trim()
                        if (nextTk.isBlank() || nextTk in payMethodTailStopWords || nextTk in KNOWN_FIELD_LABELS ||
                            nextTk.contains("给商家对账") || nextTk.contains("出示给商家") ||
                            nextTk.startsWith("202") || nextTk.all { it.isDigit() } && nextTk.length >= 10
                        ) {
                            break
                        }
                        parts.add(nextTk)
                    }
                    if (parts.isNotEmpty()) {
                        found = parts.joinToString(" ").take(36)
                        break
                    }
                }
            }
            val inlinePayLabelMatch = Regex(
                """(?:支付方式|付款方式|收款方式|扣款方式)\s*[:：]?\s*([^\s|，。,；;\n]{2,28}(?:\s*[(（]\d{4}[)）])?)"""
            ).find(strippedText)?.groupValues?.getOrNull(1)?.trim()
                ?.replace(Regex("""(?:完成付款|返回商家|返回商户|返回应用|点击给商家对账|给商家对账|完成|关闭)$"""), "")
                ?.trim()
                ?.takeIf { it.isNotBlank() && it !in KNOWN_FIELD_LABELS && !it.startsWith("202") }
            val inlineBankCardMatch = Regex("""([A-Za-z一-龥]{2,8}银行(?:信用卡|储蓄卡|借记卡))\s*[(（]?\s*(\d{4})\s*[)）]?""")
                .find(strippedText)
            val smsBankTailMatch = Regex("""【([^】]{2,8}银行)】.*?(?:尾号|账户|个人消费卡)(\d{4})(?:个人消费卡|信用卡|储蓄卡|借记卡|账户|卡)?""")
                .find(strippedText)
            val appBankTailMatch = Regex("""(?:尾号|账户|卡号|个人消费卡|信用卡|储蓄卡|借记卡)\s*[:：]?\s*(\d{4})(?!\d)""")
                .find(strippedText)
            val inferredBankName = inferBankNameFromSourceOrText(sourceAppPackage, rawText, strippedText)
            found.ifBlank {
                findValueAfterLabel("支付方式", "付款方式", "收款方式", "扣款方式", "退款方式", "退回方式", "转入账户").orEmpty()
            }.ifBlank {
                inlinePayLabelMatch.orEmpty()
            }.ifBlank {
                when {
                    inlineBankCardMatch != null -> "${inlineBankCardMatch.groupValues[1]}(${inlineBankCardMatch.groupValues[2]})"
                    smsBankTailMatch != null -> {
                        val bankName = smsBankTailMatch.groupValues[1]
                        val tail4 = smsBankTailMatch.groupValues[2]
                        val cardKind = if (strippedText.contains("信用卡") || strippedText.contains("个人消费卡")) "信用卡" else "储蓄卡"
                        "$bankName$cardKind($tail4)"
                    }
                    inferredBankName.isNotBlank() && appBankTailMatch != null -> {
                        val tail4 = appBankTailMatch.groupValues[1]
                        val matchedWalletByTail = wallets.firstOrNull { it.cardLast4?.trim() == tail4 }
                        val cardKind = when {
                            strippedText.contains("信用卡") || strippedText.contains("个人消费卡") ||
                                sourceAppPackage == "com.cmblife" || rawText.contains("com.cmblife") -> "信用卡"
                            strippedText.contains("储蓄卡") || strippedText.contains("借记卡") || strippedText.contains("一卡通") -> "储蓄卡"
                            matchedWalletByTail != null -> if (matchedWalletByTail.type.isLiability) "信用卡" else "储蓄卡"
                            else -> "信用卡"
                        }
                        "$inferredBankName$cardKind($tail4)"
                    }
                    strippedText.contains("蚂蚁花呗") || strippedText.contains("花呗") -> "花呗"
                    strippedText.contains("余额宝") -> "余额宝"
                    strippedText.contains("多多支付") -> "多多支付"
                    strippedText.contains("抖音月付") -> "抖音月付"
                    strippedText.contains("抖音支付") -> "抖音支付"
                    strippedText.contains("京东白条") -> "京东白条"
                    strippedText.contains("京东支付") -> "京东支付"
                    strippedText.contains("美团月付") -> "美团月付"
                    strippedText.contains("先用后付") -> "先用后付"
                    else -> ""
                }
            }
        }
        val billCategoryVal = findValueAfterLabel("账单分类", "商品分类").orEmpty()
        val payTimeVal = findValueAfterLabel(
            "支付时间", "付款时间", "下单时间", "拼单时间", "成交时间",
            "转账时间", "收款时间", "创建时间", "到账时间", "退款时间"
        ).orEmpty()

        val extractedTxNo = extractOrderNumberField(
            tokens = tokens,
            fullText = strippedText,
            regex = txNoRegex,
            labels = listOf("交易单号", "订单号码", "订单号", "订单编号", "转账单号", "支付宝交易号", "交易流水号", "流水号")
        )
        val extractedMerchantOrderNo = extractOrderNumberField(
            tokens = tokens,
            fullText = strippedText,
            regex = merchantOrderNoRegex,
            labels = listOf("商户单号", "商家订单号", "商户订单号")
        )
        val orderKey = extractedTxNo.ifBlank { extractedMerchantOrderNo }
        val allowReferenceTimeFallback = captureMode == "AI_NOTIFICATION" ||
            captureMode == "AI_SANDBOX" ||
            captureMode == "AI_LIVE_CASHIER" ||
            rawText.contains("[AI_NOTIFICATION") ||
            rawText.contains("[AI_SANDBOX") ||
            rawText.contains("[AI_LIVE_CASHIER")
        val explicitExtractedMillis = extractOccurredTimeMillis(
            text = if (payTimeVal.isNotBlank()) "$payTimeVal | $strippedText" else strippedText,
            referenceMillis = referenceMillis,
            orderKey = orderKey
        )
        val occurredAtMillis = explicitExtractedMillis ?: referenceMillis.takeIf { allowReferenceTimeFallback } ?: run {
            traceCollector?.let { tc ->
                tc.fieldStage = FieldExtractionStage(
                    directionType = "IGNORED",
                    amountRuleBranch = "缺失明确支付/交易时间且当前通道($captureMode)禁止采集时刻回退"
                )
            }
            return null
        }
        val occurredTimeSourceDesc = if (explicitExtractedMillis != null) {
            "账单显式交易时间(${SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.CHINA).format(java.util.Date(explicitExtractedMillis))})"
        } else {
            "实时通道采集时刻回退($captureMode)"
        }

        // 1. 识别币种与【原价 / 优惠 / 实扣】三元组（iCost 模板规范，支持医保纯支付与混合抵扣）
        val currency = when {
            strippedText.contains("USD", ignoreCase = true) || strippedText.contains("美元") || (strippedText.contains("$") && !strippedText.contains("HK$")) -> "USD"
            strippedText.contains("HKD", ignoreCase = true) || strippedText.contains("港币") || strippedText.contains("HK$") -> "HKD"
            strippedText.contains("EUR", ignoreCase = true) || strippedText.contains("欧元") || strippedText.contains("€") -> "EUR"
            strippedText.contains("JPY", ignoreCase = true) || strippedText.contains("日元") -> "JPY"
            else -> "CNY"
        }

        val hasPersonalMedicalWallet = DedicatedFundManager.findPersonalMedicalWallet(wallets) != null
        val priceBreakdown = extractPriceBreakdown(
            strippedText = strippedText,
            tokens = tokens,
            hasPersonalMedicalWallet = hasPersonalMedicalWallet
        ) ?: run {
            traceCollector?.let { tc ->
                tc.fieldStage = FieldExtractionStage(
                    directionType = "IGNORED",
                    amountRuleBranch = "未在文本中提取到有效实付金额",
                    occurredAtSummary = occurredTimeSourceDesc
                )
            }
            return null
        }
        val amount = priceBreakdown.actualPaidCents / 100.0
        if (amount <= 0.0) return null

        val payMethodVal = if (priceBreakdown.isPureMedicalInsurance) {
            "医保支付"
        } else {
            combinedPayMethod
        }
        val autoTags = if (priceBreakdown.hasMedicalInsurance) "医保" else ""

        // 2. 提取电商/支付页面的店铺名与商品名
        val (ecommerceShop, ecommerceGoods) = extractEcommerceShopAndGoods(tokens, sourceAppPackage)
        val goodsValue = explicitGoodsValue.ifBlank { ecommerceGoods }
        val (itemQuantity, quantityDesc) = extractItemQuantity(goodsValue, strippedText)

        val extractedMerchant = extractStructuredMerchant(
            strippedText = strippedText,
            tokens = tokens,
            amountTokenIndex = priceBreakdown.primaryTokenIndex,
            merchantFieldVal = merchantFieldVal.ifBlank { ecommerceShop },
            goodsValue = goodsValue,
            sourceAppPackage = sourceAppPackage,
            fallback = defaultMerchantForPackage(sourceAppPackage)
        )

        // 3. 组建 iCost 模板式结构化备注（包含：原价多少、优惠了多少、实扣多少 + 商品与支付方式）
        val cleanNote = buildCleanNote(
            goodsValue = goodsValue.takeUnless { explicitGoodsValue.isBlank() && extractedMerchant.startsWith(it) }.orEmpty(),
            payMethodVal = payMethodVal,
            statusValue = statusValue,
            priceBreakdown = priceBreakdown,
            strippedText = strippedText
        )

        // 4. 信用卡/花呗还款
        if (strippedText.contains("还款成功") || strippedText.contains("自动还款") || strippedText.contains("还花呗") || strippedText.contains("还信用卡") ||
            statusValue.contains("还款") || extractedMerchant.contains("信用卡还款") || extractedMerchant.contains("花呗还款") || extractedMerchant.contains("自动还款")
        ) {
            val creditWallet = matchWalletForPayment(payMethodVal, strippedText, sourceAppPackage, wallets, preferCredit = true)
                ?: wallets.firstOrNull { it.type.isLiability }
            val debitWallet = matchWalletForPayment(payMethodVal, strippedText, sourceAppPackage, wallets, preferCredit = false)
                ?: wallets.firstOrNull { !it.type.isLiability }

            return AiParsedTransactionResult(
                isValidTransaction = true,
                type = TransactionType.REPAYMENT.name,
                amount = amount,
                currency = currency,
                itemQuantity = itemQuantity,
                quantityDesc = quantityDesc,
                category = "信用还款",
                merchant = creditWallet?.name ?: extractedMerchant.takeIf { it.contains("还款") } ?: "信用账户还款",
                note = cleanNote.ifBlank { "信用账户自动还款" },
                sourceWalletId = debitWallet?.id,
                targetWalletId = creditWallet?.id,
                occurredAtMillis = occurredAtMillis,
                orderKey = orderKey,
                transactionNo = extractedTxNo,
                merchantOrderNo = extractedMerchantOrderNo,
                paymentMethodRaw = payMethodVal,
                confidence = 0.92f
            )
        }

        // 5. 资产内部转账
        if (strippedText.contains("零钱提现") || strippedText.contains("充值到零钱") || strippedText.contains("转入余额宝") ||
            strippedText.contains("转入零钱通") || strippedText.contains("内部转账") || strippedText.contains("提现已发起")
        ) {
            val wechatOrAlipay = wallets.firstOrNull {
                strippedText.contains("微信") && it.name.contains("微信") ||
                    (strippedText.contains("余额宝") || strippedText.contains("支付宝")) && (it.name.contains("支付宝") || it.name.contains("余额"))
            } ?: wallets.firstOrNull { !it.type.isLiability }
            val bankCard = matchWalletForPayment(
                payMethodRaw = payMethodVal,
                fullText = strippedText,
                sourceAppPackage = sourceAppPackage,
                wallets = wallets.filter { !it.type.isLiability && it.id != wechatOrAlipay?.id },
                preferCredit = false
            ) ?: wallets.lastOrNull { !it.type.isLiability && it.id != wechatOrAlipay?.id }

            val isRechargeToDigital = strippedText.contains("充值") || strippedText.contains("转入余额宝") || strippedText.contains("转入零钱通")
            return AiParsedTransactionResult(
                isValidTransaction = true,
                type = TransactionType.TRANSFER.name,
                amount = amount,
                currency = currency,
                itemQuantity = itemQuantity,
                quantityDesc = quantityDesc,
                category = "内部转账",
                merchant = "个人账户间流转",
                note = if (isRechargeToDigital) "银行卡转入数字钱包" else "数字钱包提现至银行卡",
                sourceWalletId = if (isRechargeToDigital) bankCard?.id else wechatOrAlipay?.id,
                targetWalletId = if (isRechargeToDigital) wechatOrAlipay?.id else bankCard?.id,
                occurredAtMillis = occurredAtMillis,
                orderKey = orderKey,
                transactionNo = extractedTxNo,
                merchantOrderNo = extractedMerchantOrderNo,
                paymentMethodRaw = payMethodVal,
                confidence = 0.91f
            )
        }

        // 6. 退款 / 退货 / 冲正 / 消费撤销 / 报销 / 朋友 AA 收款冲销（AC-6：先剔除 7天无理由退货/退货包运费/申请退款 等正向保障与按钮词）
        val strippedSafeguardMatches = if (traceCollector != null) {
            NON_REFUND_SAFEGUARD_OR_BUTTON_REGEX.findAll(strippedText)
                .map { it.value.trim() }
                .filter { it.isNotEmpty() }
                .distinct()
                .toList()
        } else {
            emptyList()
        }
        val textWithoutActionButtons = strippedText
            .replace(NON_REFUND_SAFEGUARD_OR_BUTTON_REGEX, " ")
            .replace("报销参考价", " ")
            .replace("订单报销", " ")
            .replace("可报销", " ")
        val hasForwardActiveOrderStatus = statusValue in setOf(
            "支付成功", "付款成功", "交易成功", "拼单成功", "待发货", "待收货", "已发货", "已签收"
        ) || (!isNotificationChannel && (
            textWithoutActionButtons.contains("买家已付款") ||
                textWithoutActionButtons.contains("等待卖家发货") ||
                textWithoutActionButtons.contains("商家已接单") ||
                textWithoutActionButtons.contains("制作中") ||
                textWithoutActionButtons.contains("待取餐") ||
                textWithoutActionButtons.contains("请取餐")
            ))
        val refundTriggerKeywords = listOf(
            "退款成功", "已全额退款", "已退款", "已退单", "退款入账", "退款到账",
            "退款通知", "退单通知", "退款提醒", "发生退款", "消费撤销", "交易冲正", "冲正", "退回"
        )
        val matchedReceivedRefundPhrase = RECEIVED_REFUND_REGEX.find(textWithoutActionButtons)?.value?.trim().orEmpty()
        val matchedRefundKws = if (traceCollector != null) {
            buildList {
                for (kw in listOf("退款", "退货", "已退单", "冲正", "撤销")) {
                    if (statusValue.contains(kw)) add("状态:$kw")
                }
                for (kw in refundTriggerKeywords) {
                    if (textWithoutActionButtons.contains(kw)) add(kw)
                }
                if (!hasForwardActiveOrderStatus && matchedReceivedRefundPhrase.isNotEmpty()) {
                    add(matchedReceivedRefundPhrase)
                }
                if (!hasForwardActiveOrderStatus && textWithoutActionButtons.contains("退货")) {
                    add("退货(无正向待履约状态)")
                }
                if (priceBreakdown.sign != '-' && (
                        textWithoutActionButtons.contains("AA分摊", ignoreCase = true) ||
                            textWithoutActionButtons.contains("收到报销") ||
                            textWithoutActionButtons.contains("报销款")
                        )
                ) {
                    add("AA分摊/报销冲销")
                }
            }.distinct()
        } else {
            emptyList()
        }
        val isRefundEvent = statusValue.contains("退款") ||
            statusValue.contains("退货") ||
            statusValue.contains("已退单") ||
            statusValue.contains("冲正") ||
            statusValue.contains("撤销") ||
            textWithoutActionButtons.contains("退款成功") ||
            textWithoutActionButtons.contains("已全额退款") ||
            textWithoutActionButtons.contains("已退款") ||
            textWithoutActionButtons.contains("已退单") ||
            textWithoutActionButtons.contains("退款入账") ||
            textWithoutActionButtons.contains("退款到账") ||
            textWithoutActionButtons.contains("退款通知") ||
            textWithoutActionButtons.contains("退单通知") ||
            textWithoutActionButtons.contains("退款提醒") ||
            textWithoutActionButtons.contains("发生退款") ||
            (!hasForwardActiveOrderStatus && matchedReceivedRefundPhrase.isNotEmpty()) ||
            textWithoutActionButtons.contains("消费撤销") ||
            textWithoutActionButtons.contains("交易冲正") ||
            textWithoutActionButtons.contains("冲正") ||
            textWithoutActionButtons.contains("退回") ||
            (!hasForwardActiveOrderStatus && textWithoutActionButtons.contains("退货")) ||
            (priceBreakdown.sign != '-' && (
                textWithoutActionButtons.contains("AA分摊", ignoreCase = true) ||
                    textWithoutActionButtons.contains("收到报销") ||
                    textWithoutActionButtons.contains("报销款")
                ))

        val baseMerchantSummary = buildString {
            append(extractedMerchant)
            when {
                merchantFieldVal.isNotBlank() && extractedMerchant == unwrapCounterpartyToken(merchantFieldVal) -> append(" (显式商户字段)")
                ecommerceShop.isNotBlank() && extractedMerchant == ecommerceShop -> append(" (电商/小程序店铺节点)")
                extractedMerchant == defaultMerchantForPackage(sourceAppPackage) -> append(" (包名默认商户兜底)")
                else -> append(" (结构化摘要/关键词提取)")
            }
        }
        val baseOrderSummary = "orderKey=${orderKey.ifBlank { "无" }} | txNo=${extractedTxNo.ifBlank { "无" }} | mchNo=${extractedMerchantOrderNo.ifBlank { "无" }}"

        if (isRefundEvent) {
            val (receiveWallet, receiveWalletBasis) = matchWalletWithReason(payMethodVal, strippedText, sourceAppPackage, wallets)
            val targetCents = (amount * 100).roundToLong()
            val targetCurrency = CurrencyCode.fromCode(currency)
            val targetCnyCents = (targetCents * CurrencyRateManager.getEffectiveRateToCny(targetCurrency)).roundToLong()
            val matchedExpense = findBestMatchingExpenseForRefund(
                recentExpenses = recentExpenses,
                orderKey = orderKey,
                extractedTxNo = extractedTxNo,
                extractedMerchantOrderNo = extractedMerchantOrderNo,
                targetCnyCents = targetCnyCents,
                occurredAtMillis = occurredAtMillis,
                extractedMerchant = extractedMerchant,
                receiveWalletId = receiveWallet?.id
            )
            val resolvedRefundWalletId = receiveWallet?.id
                ?: matchedExpense?.sourceWalletId?.takeIf { payMethodVal.isBlank() || payMethodVal.contains("原路") }
            val fallbackClassify = WeightedCategoryClassifier.classifyExpenseDetailed(
                "$extractedMerchant $goodsValue $billCategoryVal",
                extractedMerchant
            )
            val resolvedRefundCategory = matchedExpense?.category ?: fallbackClassify.category
            val isGenericChannelFallbackMerchant = extractedMerchant in setOf(
                "日常商户", "支付宝", "微信支付", "微信", "云闪付"
            )
            val resolvedRefundMerchant = if (!isGenericChannelFallbackMerchant) {
                extractedMerchant
            } else {
                matchedExpense?.merchant?.takeIf { it.isNotBlank() } ?: "商户退款"
            }
            if (traceCollector != null) {
                val refundWalletObj = wallets.firstOrNull { it.id == resolvedRefundWalletId }
                val refundWalletBasis = when {
                    receiveWallet != null -> receiveWalletBasis
                    resolvedRefundWalletId != null -> "继承关联原消费单(#${matchedExpense?.id})原路退回账户(${refundWalletObj?.name.orEmpty()})"
                    else -> receiveWalletBasis
                }
                traceCollector.fieldStage = FieldExtractionStage(
                    candidateAmounts = priceBreakdown.candidateAmounts,
                    amountRuleBranch = priceBreakdown.ruleBranch,
                    actualPaidCents = priceBreakdown.actualPaidCents,
                    originalPriceCents = priceBreakdown.originalPriceCents,
                    discountCents = priceBreakdown.discountCents,
                    directionType = TransactionType.REFUND_OFFSET.name,
                    strippedSafeguardPhrases = strippedSafeguardMatches,
                    matchedDirectionKeywords = matchedRefundKws,
                    linkedExpenseId = matchedExpense?.id,
                    merchantSummary = "$resolvedRefundMerchant (原提取:$baseMerchantSummary)",
                    orderNoSummary = baseOrderSummary,
                    occurredAtSummary = occurredTimeSourceDesc
                )
                traceCollector.mappingStage = CategoryWalletMappingStage(
                    finalCategory = resolvedRefundCategory,
                    categoryDecisionSource = if (matchedExpense != null) "REFUND_INHERITED(#${matchedExpense.id})" else "WEIGHTED_CLASSIFIER",
                    weightedKeywordsHit = fallbackClassify.matchedKeywords,
                    weightedConfidence = 0.91f,
                    finalWalletId = resolvedRefundWalletId,
                    finalWalletName = refundWalletObj?.name.orEmpty(),
                    walletMatchBasis = refundWalletBasis
                )
            }
            return AiParsedTransactionResult(
                isValidTransaction = true,
                type = TransactionType.REFUND_OFFSET.name,
                amount = amount,
                currency = currency,
                itemQuantity = itemQuantity,
                quantityDesc = quantityDesc,
                category = resolvedRefundCategory,
                merchant = resolvedRefundMerchant,
                note = cleanNote.ifBlank { "自动冲抵原消费支出" },
                targetWalletId = resolvedRefundWalletId,
                relatedExpenseId = matchedExpense?.id,
                occurredAtMillis = occurredAtMillis,
                orderKey = orderKey,
                transactionNo = extractedTxNo,
                merchantOrderNo = extractedMerchantOrderNo,
                paymentMethodRaw = payMethodVal,
                discountCents = priceBreakdown.discountCents,
                confidence = 0.91f
            )
        }

        // 7. 日常收入（仅当金额显式为 + 或状态明确为收款/存入零钱/银行入账，且不含付款成功/支付成功/支出标记）
        val hasExpenseIndicator = priceBreakdown.sign == '-' ||
            strippedText.contains("付款成功") ||
            strippedText.contains("支付成功") ||
            strippedText.contains("拼单成功") ||
            strippedText.contains("实付款") ||
            strippedText.contains("实付") ||
            strippedText.contains("支出") ||
            strippedText.contains("扣款")
        val isBankTransferIncome = strippedText.contains("银联入账") ||
            strippedText.contains("网联入账") ||
            strippedText.contains("跨行转入") ||
            strippedText.contains("本行转入") ||
            strippedText.contains("收入金额")
        val isWechatRemittanceReceipt = strippedText.contains("你已收款") ||
            strippedText.contains("资金已存入零钱") ||
            strippedText.contains("已存入你的零钱")
        val isExplicitIncome = !hasExpenseIndicator && (
            priceBreakdown.sign == '+' ||
                isBankTransferIncome ||
                isWechatRemittanceReceipt ||
                statusValue.contains("已存入零钱") ||
                statusValue.contains("已收钱") ||
                statusValue.contains("收款成功") ||
                goodsValue.contains("工资") ||
                goodsValue.contains("薪资") ||
                strippedText.contains("收到红包") ||
                strippedText.contains("二维码收款")
            )

        if (isExplicitIncome) {
            val effectiveIncomePayMethod = if (
                payMethodVal.isBlank() &&
                (isWechatRemittanceReceipt || statusValue.contains("已存入零钱")) &&
                (sourceAppPackage == "com.tencent.mm" || rawText.contains("com.tencent.mm") || strippedText.contains("零钱") || isWechatRemittanceReceipt)
            ) {
                "零钱"
            } else {
                payMethodVal
            }
            val targetWallet = matchWalletForPayment(effectiveIncomePayMethod, strippedText, sourceAppPackage, wallets, preferCredit = false)
            val incomeCategory = when {
                goodsValue.contains("工资") || goodsValue.contains("薪") || strippedText.contains("代发工资") || strippedText.contains("工资入账") -> "工资"
                strippedText.contains("收到红包") || strippedText.contains("红包") -> "红包"
                isBankTransferIncome -> "其他"
                else -> "红包"
            }
            val isGenericIncomeFallbackMerchant = extractedMerchant in setOf(
                "日常商户", "支付宝", "微信支付", "微信", "云闪付"
            )
            val incomeNote = if (effectiveIncomePayMethod != payMethodVal) {
                buildCleanNote(
                    goodsValue = goodsValue.takeUnless { explicitGoodsValue.isBlank() && extractedMerchant.startsWith(it) }.orEmpty(),
                    payMethodVal = effectiveIncomePayMethod,
                    statusValue = statusValue,
                    priceBreakdown = priceBreakdown,
                    strippedText = strippedText
                )
            } else {
                cleanNote
            }
            return AiParsedTransactionResult(
                isValidTransaction = true,
                type = TransactionType.INCOME.name,
                amount = amount,
                currency = currency,
                itemQuantity = itemQuantity,
                quantityDesc = quantityDesc,
                category = incomeCategory,
                merchant = if (!isGenericIncomeFallbackMerchant) extractedMerchant else "收款入账",
                note = incomeNote.ifBlank { "自动识别收款入账" },
                targetWalletId = targetWallet?.id,
                occurredAtMillis = occurredAtMillis,
                orderKey = orderKey,
                transactionNo = extractedTxNo,
                merchantOrderNo = extractedMerchantOrderNo,
                paymentMethodRaw = effectiveIncomePayMethod,
                confidence = 0.90f
            )
        }

        // 8. 日常消费支出 (EXPENSE)
        val classifyContext = "$extractedMerchant $goodsValue $billCategoryVal"
        val memoryHit = merchantMemoryManager?.matchMemory(classifyContext, extractedMerchant)
        var walletDecisionReason = ""
        val explicitWallet = when {
            priceBreakdown.isPureMedicalInsurance -> {
                if (priceBreakdown.medicalBreakdown.isPurePoolOnly) {
                    walletDecisionReason = "100% 医保统筹全额报销，免扣个人医保卡强制挂空"
                    null
                } else {
                    val medicalWallets = wallets.filter { isMedicalInsuranceWallet(it) }
                    if (medicalWallets.isEmpty()) {
                        walletDecisionReason = "纯医保个账支出但未建档个人医保账户，安全挂空"
                        null
                    } else {
                        val byMem = memoryHit?.preferredWalletId?.let { pid -> medicalWallets.firstOrNull { it.id == pid } }
                        if (byMem != null) {
                            walletDecisionReason = "纯医保命中商户记忆绑定医保卡(${byMem.name})"
                            byMem
                        } else {
                            val (byRule, basis) = matchWalletWithReason(payMethodVal, strippedText, sourceAppPackage, medicalWallets)
                            if (byRule != null) {
                                walletDecisionReason = basis
                                byRule
                            } else {
                                val firstMed = medicalWallets.firstOrNull()
                                walletDecisionReason = "纯医保个账默认绑定已建档个人医保卡(${firstMed?.name.orEmpty()})"
                                firstMed
                            }
                        }
                    }
                }
            }
            priceBreakdown.hasMedicalInsurance -> {
                // 混合医保支付自费主单（CR 修复 #1）：强制剔除个人医保账户候选（含历史商户记忆回退），防止自费金额误扣入医保卡
                val nonMedicalWallets = wallets.filterNot { isMedicalInsuranceWallet(it) }
                val (matchedByRule, ruleBasis) = matchWalletWithReason(payMethodVal, strippedText, sourceAppPackage, nonMedicalWallets)
                val hasExplicitPayHint = payMethodVal.isNotBlank() || nonMedicalWallets.any { w ->
                    (!w.cardLast4.isNullOrBlank() && strippedText.contains(w.cardLast4)) ||
                        strippedText.contains(w.name, ignoreCase = true)
                }
                if (hasExplicitPayHint && matchedByRule != null) {
                    walletDecisionReason = "$ruleBasis (混合医保自费主单已隔离医保卡)"
                    matchedByRule
                } else {
                    val memWallet = memoryHit?.preferredWalletId?.let { pid -> nonMedicalWallets.firstOrNull { it.id == pid } }
                    if (memWallet != null) {
                        walletDecisionReason = "商户记忆偏好账户(${memWallet.name}，已隔离医保卡)"
                        memWallet
                    } else {
                        walletDecisionReason = "$ruleBasis (混合医保自费主单)"
                        matchedByRule
                    }
                }
            }
            currency == "USD" -> {
                val (matchedByRule, ruleBasis) = matchWalletWithReason(payMethodVal, strippedText, sourceAppPackage, wallets)
                val hasExplicitPayHint = payMethodVal.isNotBlank() || wallets.any { w ->
                    (!w.cardLast4.isNullOrBlank() && strippedText.contains(w.cardLast4)) ||
                        strippedText.contains(w.name, ignoreCase = true)
                }
                if (hasExplicitPayHint && matchedByRule != null) {
                    walletDecisionReason = ruleBasis
                    matchedByRule
                } else {
                    val memWallet = memoryHit?.preferredWalletId?.let { pid -> wallets.firstOrNull { it.id == pid } }
                    if (memWallet != null) {
                        walletDecisionReason = "商户记忆偏好账户(${memWallet.name})"
                        memWallet
                    } else if (matchedByRule != null) {
                        walletDecisionReason = ruleBasis
                        matchedByRule
                    } else {
                        val usdWallet = wallets.firstOrNull { it.currency.equals("USD", ignoreCase = true) }
                        walletDecisionReason = if (usdWallet != null) "USD外币消费匹配美元账户(${usdWallet.name})" else ruleBasis
                        usdWallet
                    }
                }
            }
            else -> {
                val (matchedByRule, ruleBasis) = matchWalletWithReason(payMethodVal, strippedText, sourceAppPackage, wallets)
                val hasExplicitPayHint = payMethodVal.isNotBlank() || wallets.any { w ->
                    (!w.cardLast4.isNullOrBlank() && strippedText.contains(w.cardLast4)) ||
                        strippedText.contains(w.name, ignoreCase = true)
                }
                val explicitUnmatchedCardOrCredit = payMethodVal.isNotBlank() && matchedByRule == null && (
                    Regex("""\d{4}""").containsMatchIn(payMethodVal) ||
                        listOf("花呗", "白条", "月付", "信用购", "先用后付").any { payMethodVal.contains(it) }
                    )
                if (explicitUnmatchedCardOrCredit) {
                    walletDecisionReason = ruleBasis
                    null
                } else if (hasExplicitPayHint && matchedByRule != null) {
                    walletDecisionReason = ruleBasis
                    matchedByRule
                } else {
                    val memWallet = memoryHit?.preferredWalletId?.let { pid -> wallets.firstOrNull { it.id == pid } }
                    if (memWallet != null) {
                        walletDecisionReason = "商户记忆偏好账户(${memWallet.name})"
                        memWallet
                    } else {
                        walletDecisionReason = ruleBasis
                        matchedByRule
                    }
                }
            }
        }

        val weightedDetail = WeightedCategoryClassifier.classifyExpenseDetailed(classifyContext, extractedMerchant)
        val weightedCat = weightedDetail.category
        val weightedConf = weightedDetail.confidence
        val platformFallbackCat = when (sourceAppPackage) {
            "com.xunmeng.pinduoduo" -> "购物-拼多多"
            "com.jingdong.app.mall" -> "购物-京东"
            "com.taobao.taobao", "com.tmall.wireless" -> "购物-淘宝"
            "com.ss.android.ugc.aweme", "com.ss.android.ugc.aweme.lite",
            "com.achievo.vipshop", "com.xingin.xhs" -> "日用"
            else -> CategoryCatalog.PENDING_TRIAGE_CATEGORY
        }
        val usedPlatformFallback = weightedConf <= 0.80f && weightedCat == "餐饮"
        val resolvedWeightedCat = if (usedPlatformFallback) platformFallbackCat else weightedCat
        val rawFinalCategory = memoryHit?.category ?: resolvedWeightedCat
        val overriddenByMedical = priceBreakdown.hasMedicalInsurance &&
            memoryHit == null &&
            rawFinalCategory != "医疗" &&
            !rawFinalCategory.startsWith("医疗-")
        val finalCategory = if (overriddenByMedical) {
            CategoryCatalog.expenseCategories.firstOrNull { it.name == "医疗" }?.name ?: "医疗"
        } else {
            rawFinalCategory
        }
        val finalConfidence = when {
            memoryHit != null -> 0.98f
            CategoryCatalog.isPendingTriage(finalCategory) -> 0.65f
            priceBreakdown.hasMedicalInsurance -> maxOf(weightedConf, 0.92f)
            else -> weightedConf
        }

        if (traceCollector != null) {
            val expenseDirKws = buildList {
                if (priceBreakdown.sign == '-') add("负号金额(-)")
                for (kw in listOf("支付成功", "付款成功", "交易成功", "拼单成功", "实付款", "实付", "支出", "消费", "扣款")) {
                    if (strippedText.contains(kw)) add(kw)
                }
                if (isEmpty()) add("默认正向消费支出")
            }
            val catSource = when {
                memoryHit != null -> "MERCHANT_MEMORY"
                overriddenByMedical -> "MEDICAL_SIGNAL_OVERRIDE"
                CategoryCatalog.isPendingTriage(finalCategory) -> "PENDING_TRIAGE_FALLBACK"
                usedPlatformFallback -> "PLATFORM_PACKAGE_FALLBACK"
                else -> "WEIGHTED_CLASSIFIER(score=${weightedDetail.bestScore})"
            }
            traceCollector.fieldStage = FieldExtractionStage(
                candidateAmounts = priceBreakdown.candidateAmounts,
                amountRuleBranch = priceBreakdown.ruleBranch,
                actualPaidCents = priceBreakdown.actualPaidCents,
                originalPriceCents = priceBreakdown.originalPriceCents,
                discountCents = priceBreakdown.discountCents,
                directionType = TransactionType.EXPENSE.name,
                strippedSafeguardPhrases = strippedSafeguardMatches,
                matchedDirectionKeywords = expenseDirKws,
                linkedExpenseId = null,
                merchantSummary = baseMerchantSummary,
                orderNoSummary = baseOrderSummary,
                occurredAtSummary = occurredTimeSourceDesc
            )
            traceCollector.mappingStage = CategoryWalletMappingStage(
                finalCategory = finalCategory,
                categoryDecisionSource = catSource,
                merchantMemorySummary = if (memoryHit != null) {
                    "${memoryHit.merchantKeyword} -> ${memoryHit.category} (已用${memoryHit.hitCount}次)"
                } else "",
                weightedKeywordsHit = weightedDetail.matchedKeywords + weightedDetail.excludedCategories,
                weightedConfidence = finalConfidence,
                finalWalletId = explicitWallet?.id,
                finalWalletName = explicitWallet?.let { w ->
                    if (!w.cardLast4.isNullOrBlank()) "${w.name}(${w.cardLast4})" else w.name
                }.orEmpty(),
                walletMatchBasis = walletDecisionReason
            )
        }

        return AiParsedTransactionResult(
            isValidTransaction = true,
            type = TransactionType.EXPENSE.name,
            amount = amount,
            currency = currency,
            itemQuantity = itemQuantity,
            quantityDesc = quantityDesc,
            category = finalCategory,
            merchant = extractedMerchant,
            note = cleanNote,
            sourceWalletId = explicitWallet?.id,
            occurredAtMillis = occurredAtMillis,
            orderKey = orderKey,
            transactionNo = extractedTxNo,
            merchantOrderNo = extractedMerchantOrderNo,
            paymentMethodRaw = payMethodVal,
            discountCents = priceBreakdown.discountCents,
            tags = autoTags,
            isPureMedicalInsurance = priceBreakdown.isPureMedicalInsurance,
            confidence = finalConfidence
        )
    }

    /**
     * iCost 模板式价格解析器：
     * 同时提取【原价 (originalPriceCents)】、【优惠了多少 (discountCents)】与【实扣多少 (actualPaidCents)】。
     * 针对拼多多（如 "使用15元平台满减券,实付:,67.8元,(免运费)"、"单价: 82.8 元"）、抖音支付、京东、淘宝、美团等电商订单详情页，
     * 优先锁定「实付款 / 实付金额 / 实付 / 实扣 / 应付总额」，防止把页面顶部的商品单价或底部推荐流价格误当成实际扣款金额；
     * 同时兼容医保纯支付（自费 0.00 + 医保支付金额）与医保 + 自费混合抵扣场景。
     */
    private data class PriceBreakdownInfo(
        val actualPaidCents: Long,
        val originalPriceCents: Long,
        val discountCents: Long,
        val sign: Char?,
        val primaryTokenIndex: Int,
        val hasMedicalInsurance: Boolean = false,
        val isPureMedicalInsurance: Boolean = false,
        val medicalBreakdown: MedicalInsuranceBreakdown = MedicalInsuranceBreakdown(),
        val commercialDiscountCents: Long = 0L,
        val candidateAmounts: List<String> = emptyList(),
        val ruleBranch: String = ""
    )

    private fun findTopZeroAmountTokenIndex(tokens: List<String>): Int {
        val zeroTokenRegex = Regex("""^(?:支出金额|支出|付款|实付)?\s*[-+−]?\s*(?:¥|￥|RMB|CNY)?\s*0(?:\.0{1,2})?\s*元?$""")
        val signOrCurrencyTokens = setOf("-", "+", "−", "¥", "￥", "支出", "付款")
        for (i in tokens.indices) {
            val rawTk = tokens[i].replace(",", "").trim()
            val prevTk = tokens.getOrNull(i - 1)?.trim().orEmpty()
            if (rawTk in KNOWN_FIELD_LABELS && rawTk != "账单详情" && rawTk != "交易详情") break
            val combined = if (prevTk in signOrCurrencyTokens && rawTk.firstOrNull()?.isDigit() == true) {
                "$prevTk$rawTk"
            } else {
                rawTk
            }
            val hasMarker = combined.contains(".") || combined.contains("¥") || combined.contains("￥") ||
                combined.contains("元") || combined.startsWith("-") || combined.startsWith("−") || combined.startsWith("+")
            if (hasMarker && zeroTokenRegex.matches(combined)) {
                return if (prevTk in signOrCurrencyTokens) maxOf(0, i - 1) else i
            }
        }
        return -1
    }

    private fun extractPriceBreakdown(
        strippedText: String,
        tokens: List<String>,
        hasPersonalMedicalWallet: Boolean = false
    ): PriceBreakdownInfo? {
        val hasMedicalSignal = MEDICAL_INSURANCE_SIGNALS.any { strippedText.contains(it) }
        val medBreakdown = if (hasMedicalSignal) extractMedicalBreakdown(strippedText, tokens) else MedicalInsuranceBreakdown()
        val medicalPaidCents = medBreakdown.totalMedicalCents
        val topZeroIdx = if (hasMedicalSignal) findTopZeroAmountTokenIndex(tokens) else -1

        // 1. 严格两级优先级查找实付金额（AC-7）：
        // - 第一级（强实付标签）：实付款 / 实付金额 / 合计实付 / 实际支付 / 实扣金额 / 实扣 / 实付
        // - 第二级（弱汇总标签，仅在强实付标签未命中时启用）：应付总额 / 应付金额 / 应付款 / 需付款 / 合计 / 到手价 / 到手
        // 彻底杜绝小程序订单页上方写「实付 ¥19.80」、下方商品小计写原价「合计 ¥26.00」时被后出现的弱标签覆盖！
        val strongActualPaidRegex = Regex(
            """(?<!订单|不支持)(?:实付款|实付金额|合计实付|实际支付|实扣金额|实扣|实付)(?:\s*(?:\||[:：,，\s])*\s*(?:共减|已减|优惠|已优惠|立减)\s*(?:¥|￥)?\s*[0-9]+(?:\.[0-9]{1,2})?\s*元?)?\s*(?:[:：,，\s]|\||合计|到手价?)*\s*(?:¥|￥|RMB|CNY)?\s*([0-9]{1,7}(?:\.[0-9]{1,2})?)\s*[元)）]?"""
        )
        val weakPayableSummaryRegex = Regex(
            """(?:应付总额|应付金额|应付款|需付款)(?:\s*(?:\||[:：,，\s])*\s*(?:共减|已减|优惠|已优惠|立减)\s*(?:¥|￥)?\s*[0-9]+(?:\.[0-9]{1,2})?\s*元?)?\s*(?:[:：,，\s]|\||合计|到手价?)*\s*(?:¥|￥|RMB|CNY)?\s*([0-9]{1,7}(?:\.[0-9]{1,2})?)\s*[元)）]?|(?:合计|到手价|到手)\s*(?:[:：,，\s]|\|)*\s*(?:¥|￥|RMB|CNY)\s*([0-9]{1,7}(?:\.[0-9]{1,2})?)\s*[元)）]?"""
        )
        val refundExplicitAmountRegex = Regex(
            """(?:退款金额|退回金额|退货金额)\s*(?:[:：,，\s]|\|)*\s*(?:¥|￥|RMB|CNY)?\s*([0-9]{1,7}(?:\.[0-9]{1,2})?)\s*元?"""
        )
        var explicitActualPaidCents = 0L
        var explicitActualTokenIdx = -1
        var matchedByStrongActualPaid = false
        var selectedBranchDesc = ""

        val refundExplicitNum = refundExplicitAmountRegex.find(strippedText)?.groupValues?.getOrNull(1)?.toDoubleOrNull()
        val strongMatches = strongActualPaidRegex.findAll(strippedText).toList()
        val weakMatches = weakPayableSummaryRegex.findAll(strippedText).toList()
        val candidateList = ArrayList<String>(6)
        refundExplicitNum?.let { candidateList.add("退款金额:$it") }
        strongMatches.forEach { sm -> candidateList.add("强实付:${sm.groupValues[1]}") }
        weakMatches.forEach { wm ->
            val wg = wm.groupValues[1].ifEmpty { wm.groupValues[2] }
            if (wg.isNotEmpty()) candidateList.add("弱汇总:$wg")
        }

        if (refundExplicitNum != null && refundExplicitNum > 0.0 && (
                strippedText.contains("退款成功") ||
                    strippedText.contains("已退款") ||
                    strippedText.contains("退款到账") ||
                    strippedText.contains("退款入账") ||
                    strippedText.contains("发生退款") ||
                    strippedText.contains("退款提醒") ||
                    RECEIVED_REFUND_REGEX.containsMatchIn(strippedText)
                )
        ) {
            explicitActualPaidCents = (refundExplicitNum * 100.0).roundToLong()
            explicitActualTokenIdx = tokens.indexOfFirst { it.contains("退款金额") || it.contains("退回金额") || it.contains("退货金额") }
            selectedBranchDesc = "显式退款金额标签(¥${String.format(Locale.US, "%.2f", explicitActualPaidCents / 100.0)})"
        } else if (strongMatches.isNotEmpty()) {
            val strongDecimal = strongMatches.lastOrNull { it.groupValues[1].contains(".") }
            val chosenStrong = strongDecimal ?: strongMatches.last()
            val rawStrongStr = chosenStrong.groupValues[1]
            val strongNum = rawStrongStr.toDoubleOrNull() ?: 0.0
            if (strongNum > 0.0) {
                // 兼容端侧 OCR 在「实付款 2739」漏识小数点、而同页「到手¥27.39」保留小数点的极端情形
                val ocrDecimalRecoveredCents = if (!rawStrongStr.contains(".")) {
                    val rawDigitsAsCents = strongNum.roundToLong()
                    weakMatches.mapNotNull { wm ->
                        val wg = wm.groupValues[1].ifEmpty { wm.groupValues[2] }
                        if (wg.contains(".")) wg.toDoubleOrNull()?.let { (it * 100.0).roundToLong() } else null
                    }.firstOrNull { it == rawDigitsAsCents }
                } else {
                    null
                }
                explicitActualPaidCents = ocrDecimalRecoveredCents ?: (strongNum * 100.0).roundToLong()
                matchedByStrongActualPaid = true
                explicitActualTokenIdx = tokens.indexOfFirst {
                    it.contains("实付") || it.contains("实扣") || it.contains("实际支付")
                }
                selectedBranchDesc = if (weakMatches.isNotEmpty()) {
                    "强实付标签优先(¥${String.format(Locale.US, "%.2f", explicitActualPaidCents / 100.0)} > 忽略弱汇总标签)"
                } else {
                    "强实付标签命中(¥${String.format(Locale.US, "%.2f", explicitActualPaidCents / 100.0)})"
                }
            }
        } else if (weakMatches.isNotEmpty()) {
            val bestWeakMatch = weakMatches.lastOrNull { m ->
                val g = m.groupValues[1].ifEmpty { m.groupValues[2] }
                g.contains(".")
            } ?: weakMatches.lastOrNull()
            if (bestWeakMatch != null) {
                val rawGroup = bestWeakMatch.groupValues[1].ifEmpty { bestWeakMatch.groupValues[2] }
                val valNum = rawGroup.toDoubleOrNull() ?: 0.0
                if (valNum > 0.0) {
                    explicitActualPaidCents = (valNum * 100.0).roundToLong()
                    explicitActualTokenIdx = tokens.indexOfFirst {
                        it.contains("应付") || it.contains("需付款") || it.contains("合计") || it.contains("到手")
                    }
                    selectedBranchDesc = "弱汇总应付标签命中(¥${String.format(Locale.US, "%.2f", explicitActualPaidCents / 100.0)})"
                }
            }
        }

        // 2. 查找显式的「商品总价 / 商品总额 / 商品小计 / 合计补贴价 / 原价 / 单价 / 总价 / 订单金额」
        val originalPriceRegex = Regex(
            """(?:商品总价|商品总额|商品金额|商品小计|订单总价|订单金额|合计补贴价|原价|单价|总价|小计)\s*(?:[:：,，\s]|\|)*\s*(?:¥|￥|RMB|CNY)?\s*([0-9]{1,7}(?:\.[0-9]{1,2})?)\s*元?"""
        )
        var explicitOriginalCents = 0L
        originalPriceRegex.find(strippedText)?.groupValues?.getOrNull(1)?.toDoubleOrNull()?.let { origNum ->
            if (origNum > 0.0 && origNum < 500000.0) {
                explicitOriginalCents = (origNum * 100.0).roundToLong()
            }
        }

        // 3. 提取优惠金额（支持拼多多「使用15元平台满减券」「满减优惠2元」「平台优惠-¥3」及各平台优惠明细）
        val explicitDiscountCents = extractDiscountCents(strippedText, tokens)
        if (explicitOriginalCents == 0L && matchedByStrongActualPaid && explicitDiscountCents > 0L) {
            val matchingWeakSubtotal = weakMatches.mapNotNull { wm ->
                val wg = wm.groupValues[1].ifEmpty { wm.groupValues[2] }
                wg.toDoubleOrNull()?.let { (it * 100.0).roundToLong() }
            }.firstOrNull { it > explicitActualPaidCents && it == explicitActualPaidCents + explicitDiscountCents }
            if (matchingWeakSubtotal != null) {
                explicitOriginalCents = matchingWeakSubtotal
            }
        }

        // 3b. 纯医保支付（个人自费为 0.00 / 不含自费 / 全由医保支付）：主金额锚点固定在顶部 -0.00 / 0元 处
        val isPureMedical = hasMedicalSignal &&
            medicalPaidCents > 0L &&
            explicitActualPaidCents == 0L &&
            (topZeroIdx >= 0 || strippedText.contains("不含自费") || strippedText.contains("全由医保支付"))
        if (isPureMedical) {
            val resolvedOriginal = maxOf(explicitOriginalCents, medicalPaidCents + explicitDiscountCents)
            val commercialDisc = (resolvedOriginal - medicalPaidCents).coerceAtLeast(0L)
            val anchorIdx = if (topZeroIdx >= 0) {
                topZeroIdx
            } else {
                tokens.indexOfFirst { tk -> MEDICAL_INSURANCE_SIGNALS.any { tk.contains(it) } }
            }
            // 若账本已存在个人医保账户且纯医保同时含「统筹 + 个账」，仅将个账金额作为扣卡实付，统筹部分归入抵扣
            val pureActualCents: Long
            val pureDiscountCents: Long
            if (hasPersonalMedicalWallet && !medBreakdown.isPurePoolOnly && medBreakdown.poolSubsidyCents > 0L) {
                pureActualCents = medBreakdown.effectivePersonalDeductibleCents
                pureDiscountCents = medBreakdown.poolSubsidyCents + commercialDisc
            } else {
                pureActualCents = medicalPaidCents
                pureDiscountCents = commercialDisc
            }
            return PriceBreakdownInfo(
                actualPaidCents = pureActualCents,
                originalPriceCents = resolvedOriginal,
                discountCents = pureDiscountCents,
                sign = '-',
                primaryTokenIndex = anchorIdx,
                hasMedicalInsurance = true,
                isPureMedicalInsurance = true,
                medicalBreakdown = medBreakdown,
                commercialDiscountCents = commercialDisc,
                candidateAmounts = candidateList + listOf("医保总额:${String.format(Locale.US, "%.2f", medicalPaidCents / 100.0)}"),
                ruleBranch = "纯医保支付无个人自费(实记¥${String.format(Locale.US, "%.2f", pureActualCents / 100.0)})"
            )
        }

        // 4. 提取常规主金额（微信/支付宝账单详情、收银台划线原价+立减组合或通知栏金额）
        val strikethroughPair = if (explicitActualPaidCents == 0L && explicitOriginalCents == 0L && explicitDiscountCents > 0L && !hasMedicalSignal) {
            resolveUnlabeledStrikethroughPair(strippedText, tokens, explicitDiscountCents)
        } else {
            null
        }
        val fallbackPrimary = if (strikethroughPair == null) extractPrimaryAmount(strippedText, tokens) else null
        fallbackPrimary?.let { candidateList.add("主金额:${String.format(Locale.US, "%.2f", it.amount)}") }
        strikethroughPair?.let {
            candidateList.add("划线实付:${String.format(Locale.US, "%.2f", it.paidCents / 100.0)}")
            candidateList.add("划线原价:${String.format(Locale.US, "%.2f", it.originalCents / 100.0)}")
        }
        val primaryCents = when {
            explicitActualPaidCents > 0L -> explicitActualPaidCents
            strikethroughPair != null -> {
                selectedBranchDesc = "收银台划线原价+立减守恒(实付¥${String.format(Locale.US, "%.2f", strikethroughPair.paidCents / 100.0)} + 立减¥${String.format(Locale.US, "%.2f", explicitDiscountCents / 100.0)})"
                strikethroughPair.paidCents
            }
            else -> {
                val rawAmt = fallbackPrimary?.amount ?: return null
                val c = (rawAmt * 100.0).roundToLong()
                selectedBranchDesc = "常规主金额提取(¥${String.format(Locale.US, "%.2f", c / 100.0)})"
                c
            }
        }
        if (primaryCents <= 0L) return null

        val combinedDiscountWithMedical = explicitDiscountCents + medicalPaidCents
        // 若页面同时给出了明确的「原价/单价/商品总价/订单金额」与「实付款」（或收银台划线原价+立减守恒，或医保混合支付自费实扣），直接以 (原价 - 实扣) 作为最精确的优惠/抵扣金额！
        val resolvedDiscountCents: Long
        val resolvedOriginalCents: Long
        if (strikethroughPair != null) {
            resolvedOriginalCents = strikethroughPair.originalCents
            resolvedDiscountCents = explicitDiscountCents
        } else if ((explicitActualPaidCents > 0L || medicalPaidCents > 0L) && explicitOriginalCents >= primaryCents) {
            resolvedOriginalCents = explicitOriginalCents
            resolvedDiscountCents = explicitOriginalCents - primaryCents
        } else if (combinedDiscountWithMedical > 0L) {
            resolvedDiscountCents = combinedDiscountWithMedical
            resolvedOriginalCents = primaryCents + combinedDiscountWithMedical
        } else {
            resolvedDiscountCents = 0L
            resolvedOriginalCents = primaryCents
        }
        val resolvedCommercialDiscount = (resolvedDiscountCents - medicalPaidCents).coerceAtLeast(0L)

        return PriceBreakdownInfo(
            actualPaidCents = primaryCents,
            originalPriceCents = resolvedOriginalCents,
            discountCents = resolvedDiscountCents,
            sign = when {
                explicitActualPaidCents > 0L -> '-'
                strikethroughPair != null -> '-'
                else -> fallbackPrimary?.sign
            },
            primaryTokenIndex = when {
                explicitActualTokenIdx >= 0 -> explicitActualTokenIdx
                strikethroughPair != null -> strikethroughPair.anchorTokenIndex
                else -> fallbackPrimary?.tokenIndex ?: -1
            },
            hasMedicalInsurance = hasMedicalSignal && medicalPaidCents > 0L,
            isPureMedicalInsurance = false,
            medicalBreakdown = medBreakdown,
            commercialDiscountCents = resolvedCommercialDiscount,
            candidateAmounts = candidateList.distinct(),
            ruleBranch = selectedBranchDesc
        )
    }

    private data class StrikethroughPairInfo(
        val paidCents: Long,
        val originalCents: Long,
        val anchorTokenIndex: Int
    )

    private fun resolveUnlabeledStrikethroughPair(
        strippedText: String,
        tokens: List<String>,
        discountCents: Long
    ): StrikethroughPairInfo? {
        if (discountCents <= 0L) return null
        val discountHints = listOf("优惠", "立减", "抵扣", "减免", "补贴", "红包", "代金券", "余额")
        val amountCandidateRegex = Regex("""(?:¥|￥)\s*([0-9]{1,7}(?:\.[0-9]{1,2})?)|([0-9]{1,7}(?:\.[0-9]{1,2})?)\s*元""")
        val candidates = mutableListOf<Pair<Long, Int>>()

        for (i in tokens.indices) {
            val tk = tokens[i].replace(",", "").trim()
            val prevTk = tokens.getOrNull(i - 1)?.trim().orEmpty()
            if (discountHints.any { tk.contains(it) } ||
                (prevTk.isNotEmpty() && !amountCandidateRegex.containsMatchIn(prevTk) && discountHints.any { prevTk.contains(it) })
            ) {
                continue
            }
            for (m in amountCandidateRegex.findAll(tk)) {
                val numStr = m.groupValues[1].ifEmpty { m.groupValues[2] }
                val cents = numStr.toDoubleOrNull()?.let { (it * 100.0).roundToLong() } ?: continue
                if (cents > 0L) {
                    candidates.add(cents to i)
                }
            }
        }

        if (candidates.size < 2 && tokens.size <= 2) {
            val cleanedInline = strippedText
                .replace(
                    Regex("""(?:百次立减|随机立减|笔笔立减|支付立减|银行卡立减|碰一下立减|官方立减|支付优惠|优惠|立减|抵扣|减免)\s*[:：]?\s*[-−]?\s*(?:¥|￥)?\s*[-−]?\s*[0-9]{1,5}(?:\.[0-9]{1,2})?\s*元?"""),
                    " "
                )
            candidates.clear()
            for (m in amountCandidateRegex.findAll(cleanedInline)) {
                val numStr = m.groupValues[1].ifEmpty { m.groupValues[2] }
                val cents = numStr.toDoubleOrNull()?.let { (it * 100.0).roundToLong() } ?: continue
                if (cents > 0L) {
                    candidates.add(cents to 0)
                }
            }
        }

        for (a in candidates) {
            for (b in candidates) {
                if (a.first < b.first && a.first + discountCents == b.first) {
                    return StrikethroughPairInfo(
                        paidCents = a.first,
                        originalCents = b.first,
                        anchorTokenIndex = minOf(a.second, b.second)
                    )
                }
            }
        }
        return null
    }

    private fun extractDiscountCents(strippedText: String, tokens: List<String>): Long {
        // 1. 优先检查是否有「共减 / 已优惠 / 优惠合计 / 总优惠 / 优惠金额 / 满减优惠 / 使用X元...券」（兼容京东 "共减¥22.49" 无“元”字格式）
        val pddCouponDiscountRegex = Regex(
            """(?:共减|已优惠|优惠合计|总优惠|优惠金额|共计优惠|满减优惠)\s*(?:[:：,，\s]|\|)*\s*(?:¥|￥|-|−)?\s*([0-9]{1,5}(?:\.[0-9]{1,2})?)\s*元?|(?:使用|已享)\s*(?:[:：,，\s]|\|)*\s*(?:¥|￥|-|−)?\s*([0-9]{1,5}(?:\.[0-9]{1,2})?)\s*元"""
        )
        pddCouponDiscountRegex.find(strippedText)?.let { m ->
            val rawVal = m.groupValues[1].ifEmpty { m.groupValues[2] }
            val v = rawVal.toDoubleOrNull()
            if (v != null && v > 0.0 && v < 50000.0) {
                return (v * 100.0).roundToLong()
            }
        }

        // 2. 扫描各分项优惠（店铺优惠、平台优惠、百亿补贴、百次立减、随机立减、支付立减、立减、支付优惠等）
        val itemDiscountRegex = Regex(
            """(?:店铺优惠|平台优惠|百亿补贴|百次立减|随机立减|笔笔立减|支付立减|银行卡立减|碰一下立减|支付宝立减|微信立减|云闪付立减|官方立减|多多支付立减|抖音支付优惠|支付优惠|首单立减|立减优惠|优惠券|店铺券|平台券|红包抵扣|代金券|京豆抵扣|京豆|淘金币|省钱月卡|优惠|立减|抵扣|减免)\s*(?:[:：,，\s]|\|)*\s*(?:[-−]\s*)?(?:¥|￥)?\s*(?:[-−]\s*)?([0-9]{1,5}(?:\.[0-9]{1,2})?)\s*元?"""
        )
        var sumCents = 0L
        val seenMatches = mutableSetOf<String>()
        for (m in itemDiscountRegex.findAll(strippedText)) {
            val rawMatch = m.value.trim()
            val valNum = m.groupValues[1].toDoubleOrNull() ?: continue
            if (valNum > 0.0 && valNum < 20000.0 && seenMatches.add(rawMatch)) {
                sumCents += (valNum * 100.0).roundToLong()
            }
        }
        if (sumCents > 0L) return sumCents

        for (i in tokens.indices) {
            val tk = tokens[i]
            if (tk.contains("优惠") || tk.contains("立减") || tk.contains("补贴") || tk.contains("抵扣") || tk.contains("减免")) {
                val combined = "$tk | ${tokens.getOrNull(i + 1).orEmpty()}"
                val m = itemDiscountRegex.find(combined)
                val valNum = m?.groupValues?.getOrNull(1)?.toDoubleOrNull()
                if (valNum != null && valNum > 0.0 && valNum < 20000.0) {
                    return (valNum * 100.0).roundToLong()
                }
            }
        }
        return 0L
    }

    private fun extractOrderNumberField(
        tokens: List<String>,
        fullText: String,
        regex: Regex,
        labels: List<String>
    ): String {
        val codeTokenRegex = Regex("""^[0-9A-Za-z_-]{2,44}$""")
        fun cleanOcrOrderCode(raw: String): String {
            var s = raw.trim()
            if (s.contains("复制")) {
                // 京东订单号与“复制”按钮之间有竖线分隔符 `|`，OCR 常将 `| 复制` 识别为 `1复制`
                s = s.substringBefore("复制").trim()
                if (s.length == 17 && s.endsWith("1") && s.all { it.isDigit() }) {
                    s = s.dropLast(1)
                }
            }
            return s
        }
        for (i in tokens.indices) {
            val tk = tokens[i]
            if (labels.any { tk.equals(it, ignoreCase = true) }) {
                val rawFirstPart = tokens.getOrNull(i + 1)?.trim().orEmpty()
                val firstPart = cleanOcrOrderCode(rawFirstPart)
                if (firstPart.matches(codeTokenRegex) && firstPart.any { it.isDigit() }) {
                    val secondPart = cleanOcrOrderCode(tokens.getOrNull(i + 2)?.trim().orEmpty())
                    val combined = if (
                        !rawFirstPart.contains("复制") &&
                        secondPart.isNotEmpty() &&
                        secondPart.length <= 16 &&
                        secondPart.all { it.isDigit() } &&
                        secondPart !in KNOWN_FIELD_LABELS
                    ) {
                        firstPart + secondPart
                    } else {
                        firstPart
                    }
                    if (combined.length >= 8) return combined
                }
            }
        }
        val fallbackRaw = regex.find(fullText)?.groupValues?.getOrNull(1)?.trim().orEmpty()
        if (fallbackRaw.length == 17 && fallbackRaw.endsWith("1") && fallbackRaw.all { it.isDigit() } && fullText.contains("${fallbackRaw}复制")) {
            return fallbackRaw.dropLast(1)
        }
        return fallbackRaw
    }

    private data class ExtractedAmountInfo(
        val amount: Double,
        val sign: Char?,
        val tokenIndex: Int
    )

    private fun extractPrimaryAmount(
        strippedText: String,
        tokens: List<String>
    ): ExtractedAmountInfo? {
        val tokenAmountRegex = Regex("""^(?:(支付成功|付款成功|扣款成功|收款成功|已支付|已付款|已收款|支出金额|收入金额|支出|付款|消费|收入|收款)\s*[:：]?\s*)?([-+−])?\s*(?:¥|￥|RMB|CNY|USD|HKD|EUR|JPY|\$)?\s*([0-9]{1,7}(?:\.[0-9]{1,2})?)\s*(?:元)?$""")
        val signOrCurrencyTokens = setOf("-", "+", "−", "¥", "￥", "支出", "收入", "付款", "收款", "支出金额", "收入金额")
        val waterfallNextLabels = setOf("新人价", "券后价", "秒杀价", "限时价", "尝鲜价", "折后价")
        val nonPrimaryAmountPrevLabels = setOf(
            "订单金额", "订单总价", "商品总价", "商品总额", "商品金额", "原价", "总价", "单价"
        ) + MEDICAL_INSURANCE_SIGNALS
        for (i in tokens.indices) {
            val rawTk = tokens[i].replace(",", "").trim()
            if (isPromoOrNotificationSentenceNoise(rawTk) && !STATUS_WITH_AMOUNT_NOISE_REGEX.matches(rawTk)) {
                continue
            }
            val prevTk = tokens.getOrNull(i - 1)?.trim()?.trimEnd(':', '：').orEmpty()
            val nextTk = tokens.getOrNull(i + 1)?.trim().orEmpty()
            val tk = if (prevTk in signOrCurrencyTokens && rawTk.firstOrNull()?.isDigit() == true) {
                "$prevTk$rawTk"
            } else {
                rawTk
            }
            val hasExplicitMarker = tk.contains(".") || tk.contains("¥") || tk.contains("￥") ||
                tk.contains("元") || tk.startsWith("支出") || tk.startsWith("收入") ||
                tk.startsWith("付款") || tk.startsWith("收款") ||
                tk.startsWith("支付成功") || tk.startsWith("已支付") || tk.startsWith("已付款") || tk.startsWith("已收款") ||
                tk.startsWith("-") || tk.startsWith("+") || tk.startsWith("−")
            if (!hasExplicitMarker) continue

            if (prevTk in nonPrimaryAmountPrevLabels || prevTk.contains("医保") ||
                prevTk.contains("优惠") || prevTk.contains("立减") || prevTk.contains("抵扣") ||
                prevTk.contains("减免") || prevTk.contains("本月支出") || prevTk.contains("累计") ||
                prevTk.contains("余额") || prevTk in waterfallNextLabels ||
                nextTk in waterfallNextLabels || nextTk.startsWith("已售") || nextTk.startsWith("店铺销量")
            ) {
                continue
            }
            val m = tokenAmountRegex.matchEntire(tk) ?: continue
            val prefixWord = m.groupValues[1]
            val explicitSign = m.groupValues[2].firstOrNull()?.let { if (it == '−') '-' else it }
            val inferredSign = explicitSign ?: when (prefixWord) {
                "支出", "支出金额", "付款", "消费", "支付成功", "付款成功", "扣款成功", "已支付", "已付款" -> '-'
                "收入", "收入金额", "收款", "收款成功", "已收款" -> '+'
                else -> null
            }
            val num = m.groupValues[3].toDoubleOrNull() ?: continue
            if (num > 0.0) {
                return ExtractedAmountInfo(
                    amount = num,
                    sign = inferredSign,
                    tokenIndex = if (prevTk in signOrCurrencyTokens) maxOf(0, i - 1) else i
                )
            }
        }

        // 先剥离银行短信尾部的「余额1257.79元」、领券横幅噪音及订单原价/医保抵扣子句，防止把卡内余额或领券金额误识别为主金额
        val medicalClauseAlt = MEDICAL_INSURANCE_SIGNALS.sortedByDescending { it.length }.joinToString("|") { Regex.escape(it) }
        val textWithoutBalanceClause = strippedText
            .replace(
                Regex("""(?:可用余额|账户余额|当前余额|余额)\s*[:：]?\s*(?:¥|￥|RMB|CNY)?\s*[0-9,]+(?:\.[0-9]{1,2})?\s*元?"""),
                " "
            )
            .replace(
                Regex("""(?:你有|您有)[^\n|，。]{0,20}(?:满减券|优惠券|代金券|立减金|红包)待领取"""),
                " "
            )
            .replace(
                Regex("""(?:订单金额|订单总价|商品总价|商品总额|商品金额|原价|$medicalClauseAlt)\s*(?:[:：,，\s]|\|)*\s*(?:[-−+]\s*)?(?:¥|￥|RMB|CNY)?\s*(?:[-−+]\s*)?[0-9,]+(?:\.[0-9]{1,2})?\s*元?"""),
                " "
            )
        val inlineAmountRegex = Regex(
            """(?<!本月)(?:¥|￥|RMB|CNY|USD|HKD|EUR|JPY|HK\$|\$|€|支出金额[:：]?|收入金额[:：]?|付款金额[:：]?|收款金额[:：]?|退款金额[:：]?|退回金额[:：]?|退货金额[:：]?|金额[:：]?|付款[:：]?|已支付|支出|消费撤销|交易冲正|冲正|消费|转出|银联入账|网联入账|发生退款|退款到账|已退款|已退单|退货|退款|退回|入账|到账|自动还款|还款|收入|收款)\s*(?:人民币|RMB|CNY|¥|￥)?\s*([-+−])?\s*([0-9]+(?:\.[0-9]{1,2})?)|([-+−])?\s*([0-9]+(?:\.[0-9]{1,2})?)\s*(?:元|美元|港币|欧元|日元)|(?:^|\||\s)([-+−])\s*([0-9]{1,7}\.[0-9]{1,2})(?=\s|\||$)"""
        )
        for (m in inlineAmountRegex.findAll(textWithoutBalanceClause)) {
            val matchedText = m.value
            val signStr = m.groupValues[1].ifEmpty { m.groupValues[3] }.ifEmpty { m.groupValues[5] }
            val explicitSign = signStr.firstOrNull()?.let { if (it == '−') '-' else it }
            val inferredSign = explicitSign ?: when {
                matchedText.contains("退款") || matchedText.contains("退货") ||
                    matchedText.contains("退单") || matchedText.contains("退回") ||
                    matchedText.contains("冲正") || matchedText.contains("撤销") ||
                    matchedText.contains("收入") || matchedText.contains("收款") ||
                    matchedText.contains("入账") || matchedText.contains("到账") -> '+'
                matchedText.contains("支出") || matchedText.contains("消费") ||
                    matchedText.contains("付款") || matchedText.contains("已支付") ||
                    matchedText.contains("转出") -> '-'
                else -> null
            }
            val numStr = m.groupValues[2].ifEmpty { m.groupValues[4] }.ifEmpty { m.groupValues[6] }
            val num = numStr.toDoubleOrNull() ?: continue
            if (num > 0.0) {
                val matchedTokenIdx = tokens.indexOfFirst { tk ->
                    tk.contains(numStr) && !tk.contains("余额") && !tk.contains("待领取")
                }
                return ExtractedAmountInfo(amount = num, sign = inferredSign, tokenIndex = matchedTokenIdx)
            }
        }

        return null
    }

    /**
     * 从拼多多、京东、抖音、淘宝订单详情 token 流中智能提取【店铺名称】与【商品标题】
     */
    private fun extractEcommerceShopAndGoods(
        tokens: List<String>,
        sourceAppPackage: String?
    ): Pair<String, String> {
        var shopCandidate = ""
        var goodsCandidate = ""
        val hexOrAssetRegex = Regex("""^[0-9a-fA-F-]{16,}(\.[a-zA-Z0-9._-]+)?$""")
        val statusNoiseWords = setOf(
            "订单详情", "交易成功", "支付成功", "拼单成功", "待发货", "待收货", "已发货", "已完成", "已签收",
            "待评价", "交易完成", "买家已付款", "等待卖家发货", "商家已接单", "复制", "联系卖家", "联系商家",
            "官方客服", "申请售后", "申请退款", "售后详情", "钱款去向", "退换", "退换/售后", "加入购物车", "加购物车",
            "再来一单", "再次拼单", "再次购买", "查看发票", "退换无忧", "感谢您在京东购物，欢迎您再次光临！",
            "在线支付", "普通快递", "快递运输", "预约配送", "配送服务", "服务保障", "退换货运费险",
            "查看物流", "实付款", "应付款", "应付金额", "商品总价", "商品总额", "分享商品", "购后小助手", "查看使用说明书", "7天价保",
            "7天无理由退货", "正品险", "退货包运费", "退货包运费保障中", "退货包运费已失效", "下单店铺在直播中",
            "直播中", "先用后付", "立享低价", "狂降，火热进行中", "消费提醒", "立即评价", "确认收货", "电子普通发票", "个人"
        )

        fun isNoiseOrAddressToken(s: String): Boolean {
            if (s.length < 2 || s in KNOWN_FIELD_LABELS || s in GENERIC_MERCHANT_BLACKLIST || s in statusNoiseWords) return true
            if (AMOUNT_OR_POINTS_MERCHANT_NOISE_REGEX.matches(s) || REWARD_POINTS_NOISE_REGEX.matches(s)) return true
            if (isPromoOrNotificationSentenceNoise(s)) return true
            if (s.startsWith("立即领取") || s.startsWith("点击领取") || s.startsWith("去领取")) return true
            if (s.contains(".png") || s.contains(".jpg") || s.contains(".webp") || s.contains("%3E") || hexOrAssetRegex.matches(s)) return true
            if (s.startsWith("物流轨迹") || s.startsWith("收货人") || s.startsWith("订单编号") || s.startsWith("交易单号") ||
                s.startsWith("商品快照") || s.startsWith("发生交易争议") || s.startsWith("查看更多") || s.startsWith("多人团") ||
                s.startsWith("狂降") || s.startsWith("退款成功") || s.startsWith("已购规格") || s.startsWith("请在") ||
                s.startsWith("预计") || s.startsWith("感谢您在京东购物") || s.startsWith("回头客") || s.startsWith("回头容") ||
                s.startsWith("无理由退货") || s.startsWith("快速解决") || s.startsWith("帮我催") || s.startsWith("商品降价") ||
                s.startsWith("评价得") || s.startsWith("进店") || s.startsWith("共减") || s.startsWith("0到手") || s.startsWith("到手") ||
                s.startsWith("取餐码") || s.startsWith("取茶号") || s.startsWith("取单号") || s.startsWith("前方还有") ||
                s.startsWith("请取餐") || s.startsWith("请尽快取餐") || s.startsWith("已完成") || s.startsWith("感谢光临") ||
                s == "制作中" || s == "待取餐" || s == "商家已接单" || s == "门店自取"
            ) return true
            if (s.contains("好评") || s.contains("价保") || s.contains("双倍赔") || s.contains("退款/售后") ||
                s.contains("判断依据") || s.contains("交易快照") || s.contains("不开发票") || s.contains("微信支付") ||
                s.contains("储蓄卡") || s.contains("信用卡") || s.contains("借记卡") || s.contains("银行卡") ||
                s.contains("付款方式") || s.contains("支付方式") || s.contains("扣款方式") ||
                s.contains("给商家对账") || s.contains("出示给商家") || s.contains("返回商家") || s.contains("返回商户") ||
                s.contains("已制作完成") || s.contains("放入取餐柜") ||
                s.contains("立减") || s.contains("优惠券") || s.contains("满减券") || s.contains("抵扣券") || s.contains("消费券") || s.contains("红包抵扣") || s.endsWith("银行")
            ) return true
            if (s.contains("****") || (s.contains("路") && (s.contains("院") || s.contains("号") || s.contains("门") || s.contains("小区"))) ||
                (s.contains("省") && s.contains("市") && s.contains("区"))
            ) return true
            return false
        }

        // 1. 优先识别拼多多/京东显式带「商品名称：xxx,单价: yyy」的结构化商品节点，并向上回溯提取紧邻的真实店铺名
        val explicitGoodsRegex = Regex("""商品名称[:：]\s*([^,，|]+)""")
        for (i in tokens.indices) {
            val tk = tokens[i]
            val m = explicitGoodsRegex.find(tk)
            if (m != null) {
                goodsCandidate = m.groupValues[1].trim().take(28)
                for (backIdx in (i - 1) downTo maxOf(0, i - 4)) {
                    val prev = tokens[backIdx].trim().removeSuffix(">").removeSuffix("＞").trim()
                    if (prev.length in 2..22 && !isNoiseOrAddressToken(prev) && !prev.contains("实付") && !prev.contains("单价")) {
                        shopCandidate = prev
                        break
                    }
                }
                break
            }
        }

        // 2. 若未命中显式「商品名称：」，扫描常规电商店铺名与商品标题（跳过付款方式标签紧随的银行卡/渠道值节点）
        val itemQuantityLineRegex = Regex("""(?:[×xX＊*]\s*\d+|\d+\s*(?:杯|份|件|个|盒|袋|瓶|罐|串|碗|桶))$""")
        val branchStoreSuffixRegex = Regex("""[(（][^()（）]{1,18}(?:店|分店|餐厅|门店)[)）]$""")
        val paymentFieldLabels = setOf("支付方式", "付款方式", "收款方式", "扣款方式", "退款方式", "退回方式", "转入账户")
        for (idx in tokens.indices) {
            val prevLabel = tokens.getOrNull(idx - 1)?.trim().orEmpty()
            if (prevLabel in paymentFieldLabels) continue
            val clean = tokens[idx].trim().removeSuffix(">").removeSuffix("＞").trim()
            if (isNoiseOrAddressToken(clean)) continue

            if (shopCandidate.isBlank() && clean.length in 2..28 && !itemQuantityLineRegex.containsMatchIn(clean) && (
                    clean.endsWith("旗舰店") || clean.endsWith("专卖店") || clean.endsWith("专营店") ||
                        clean.endsWith("自营店") || clean.endsWith("官方店") || clean.endsWith("杂货铺") ||
                        clean.endsWith("优选店") || clean.endsWith("小店") || clean.endsWith("超市") ||
                        clean.contains("京东自营") || clean.endsWith("自营") || clean.startsWith("百亿补贴·") ||
                        branchStoreSuffixRegex.containsMatchIn(clean)
                    )
            ) {
                shopCandidate = clean
                continue
            }

            val isExplicitQuantityItem = itemQuantityLineRegex.containsMatchIn(clean) && clean.length in 4..50
            if (goodsCandidate.isBlank() &&
                (clean.length in 6..50 || isExplicitQuantityItem) &&
                !clean.startsWith("202") &&
                !clean.all { it.isDigit() || it == '.' || it == '-' || it == ':' || it == '¥' || it == '￥' } &&
                clean.count { it.isDigit() } < clean.length / 2
            ) {
                if (clean != shopCandidate && !clean.contains("实付") && !clean.contains("优惠") && !clean.contains("联系方式")) {
                    goodsCandidate = clean.take(28)
                }
            }
        }
        return shopCandidate to goodsCandidate
    }

    private fun defaultMerchantForPackage(sourceAppPackage: String?): String = when (sourceAppPackage) {
        "com.xunmeng.pinduoduo" -> "拼多多"
        "com.jingdong.app.mall" -> "京东"
        "com.ss.android.ugc.aweme", "com.ss.android.ugc.aweme.lite" -> "抖音商城"
        "com.taobao.taobao" -> "淘宝"
        "com.tmall.wireless" -> "天猫"
        "com.sankuai.meituan", "com.sankuai.meituan.takeoutnew" -> "美团"
        "me.ele" -> "饿了么"
        "com.achievo.vipshop" -> "唯品会"
        "com.xingin.xhs" -> "小红书"
        "com.eg.android.AlipayGphone" -> "支付宝"
        "com.tencent.mm" -> "微信支付"
        "com.unionpay" -> "云闪付"
        else -> "日常商户"
    }

    private fun unwrapCounterpartyToken(raw: String): String {
        var s = raw.trim()
            .removePrefix("转账-转给")
            .removePrefix("转账-来自")
            .removePrefix("扫二维码付款-给")
            .removePrefix("二维码收款-来自")
            .removePrefix("二维码付款-给")
            .removePrefix("付款-给")
            .trim()
        Regex("""^待(.+?)(?:确认收款|确认收钱|收款)$""").matchEntire(s)?.let { m ->
            val inner = m.groupValues[1].trim()
            if (inner.isNotBlank()) s = inner
        }
        return s
    }

    private fun extractStructuredMerchant(
        strippedText: String,
        tokens: List<String>,
        amountTokenIndex: Int,
        merchantFieldVal: String,
        goodsValue: String,
        sourceAppPackage: String?,
        fallback: String
    ): String {
        val unwrappedFieldVal = unwrapCounterpartyToken(merchantFieldVal)
        if (isCleanMerchantCandidate(unwrappedFieldVal)) {
            return unwrappedFieldVal
        }

        // 1. 优先识别微信转账/扫码收付款详情页显式带有「扫二维码付款-给XXX」「转账-转给XXX」「待XXX确认收款」的真实交易对手节点
        val explicitCounterpartyPrefixes = listOf(
            "扫二维码付款-给",
            "二维码收款-来自",
            "二维码付款-给",
            "转账-转给",
            "转账-来自"
        )
        for (tk in tokens) {
            val trimmed = tk.trim()
            if (explicitCounterpartyPrefixes.any { trimmed.startsWith(it) } ||
                (trimmed.startsWith("待") && (trimmed.endsWith("确认收款") || trimmed.endsWith("确认收钱")))
            ) {
                val candidate = unwrapCounterpartyToken(trimmed)
                if (isCleanMerchantCandidate(candidate)) {
                    return candidate
                }
            }
        }

        // 2. 识别银行扣款/退货/冲正/入账短信及掌上生活等银行 App 通知中的动账摘要与商户（兼容「您尾号3354的招行信用卡...」及无月份「18日12时28分」）
        Regex("""(?:尾号|账户)\s*\d{4}\s*(?:的)?(?:[A-Za-z一-龥]{0,6}(?:银行|招行|工行|建行|农行|中行|交行|邮储|兴业|中信|浦发|广发|光大|民生|平安))?(?:个人消费卡|账户|信用卡|储蓄卡|借记卡|一卡通|卡)?(?:\s*(?:于|在)?(?:(?:\d{2,4}年)?\d{1,2}月\d{1,2}日|\d{1,2}日)?(?:\s*\d{1,2}[:时]\d{2}(?:[:分]\d{2}秒?)?)?)?\s*(?:在|于|向)?([^\s|,，。；;\n]{2,36})""").find(strippedText)?.let { m ->
            val rawAction = m.groupValues[1].trim()
                .replace(Regex("""(?:发生)?(?:消费撤销|交易冲正|冲正|退货|已退款|已退单|退款|退回|消费|支出|扣款|入账|收入)(?:金额|交易)?(?:人民币|RMB|CNY|[0-9¥￥:：-]).*$"""), "")
            val cleanedAction = rawAction
                .removePrefix("快捷支付-")
                .removePrefix("快捷支付—")
                .removePrefix("快捷消费-")
                .removePrefix("财付通-")
                .removePrefix("支付宝-")
                .removePrefix("微信支付-")
                .removePrefix("银联消费-")
                .removePrefix("POS消费-")
                .removePrefix("消费-")
                .removePrefix("退货-")
                .trim()
            if (isCleanMerchantCandidate(cleanedAction)) {
                return cleanedAction
            }
        }

        var titleBeforeAmount: String? = null
        if (amountTokenIndex > 0) {
            for (idx in (amountTokenIndex - 1) downTo maxOf(0, amountTokenIndex - 4)) {
                val candidate = unwrapCounterpartyToken(tokens[idx])
                if (isCleanMerchantCandidate(candidate)) {
                    titleBeforeAmount = candidate
                    break
                }
            }
        }

        if (!titleBeforeAmount.isNullOrBlank()) {
            return titleBeforeAmount
        }

        // 2b. 支付宝/云闪付收银台完成页常将收款商户置于主金额正下方（如 `支付成功 | ¥0.08 | 羊驼老头 | ¥0.10 | 百次立减 | -¥0.02 | 付款方式 | ...`）
        if (amountTokenIndex >= 0 && amountTokenIndex + 1 < tokens.size) {
            for (idx in (amountTokenIndex + 1)..minOf(tokens.lastIndex, amountTokenIndex + 3)) {
                val rawNext = tokens[idx].trim()
                if (rawNext in KNOWN_FIELD_LABELS) break
                val candidate = unwrapCounterpartyToken(rawNext)
                if (! candidate.startsWith("¥") &&
                    !candidate.startsWith("￥") &&
                    !candidate.startsWith("-") &&
                    !candidate.startsWith("+") &&
                    !candidate.startsWith("−") &&
                    isCleanMerchantCandidate(candidate)
                ) {
                    return candidate
                }
            }
        }

        // 2c. 兼容端侧 OCR 单行空格分隔的收银台文本（如 `支付成功 ¥18.50 羊驼老头 付款方式 花呗 完成`）
        if (tokens.size <= 2) {
            val spaceParts = strippedText.split(Regex("""\s+""")).map { it.trim() }.filter { it.isNotEmpty() }
            var skipNextPayValue = false
            for (part in spaceParts) {
                if (skipNextPayValue) {
                    skipNextPayValue = false
                    continue
                }
                if (part in setOf("支付方式", "付款方式", "收款方式", "扣款方式")) {
                    skipNextPayValue = true
                    continue
                }
                if (part.startsWith("¥") || part.startsWith("￥") || part.startsWith("-") || part.startsWith("+") || part.startsWith("−")) {
                    continue
                }
                val candidate = unwrapCounterpartyToken(part)
                if (isCleanMerchantCandidate(candidate)) {
                    return candidate
                }
            }
        }

        val patterns = listOf(
            Regex("""(?:商户名称|商户全称|店铺名称|卖家名称|商家名称|收款方|向商户|向|在|商户)[:：\s]*【?([^\s|,，。；;】\n]{2,22})】?"""),
            Regex("""微信支付[:：]\s*([^\s|,，。；;\n]{2,18})""")
        )
        for (p in patterns) {
            for (m in p.findAll(strippedText)) {
                val candidate = unwrapCounterpartyToken(m.groupValues[1])
                if (isCleanMerchantCandidate(candidate)) {
                    return candidate
                }
            }
        }

        merchantMemoryManager?.memoriesFlow?.value?.firstOrNull {
            strippedText.contains(it.merchantKeyword, ignoreCase = true)
        }?.let { return unwrapCounterpartyToken(it.merchantKeyword) }

        val knownMerchants = listOf(
            "瑞幸咖啡", "星巴克", "Manner", "霸王茶姬", "喜茶", "奈雪", "蜜雪冰城", "古茗", "茶百道",
            "盒马", "山姆会员商店", "叮咚买菜", "朴朴超市", "唐久", "全家", "罗森", "7-Eleven", "美宜佳",
            "美团外卖", "美团", "饿了么", "麦当劳", "肯德基", "海底捞", "萨莉亚", "必胜客",
            "滴滴出行", "高德打车", "12306", "山东高速", "中国石化", "中国石油", "哈啰",
            "京东自营", "京东", "拼多多", "抖音商城", "抖音支付", "淘宝", "天猫", "唯品会", "优衣库", "GitHub", "OpenAI"
        )
        knownMerchants.firstOrNull { strippedText.contains(it, ignoreCase = true) }?.let { return it }

        val unwrappedGoods = unwrapCounterpartyToken(goodsValue)
        if (isCleanMerchantCandidate(unwrappedGoods)) {
            return unwrappedGoods.take(16)
        }

        return fallback
    }

    private fun isCleanMerchantCandidate(candidate: String): Boolean {
        val clean = candidate.trim()
        if (clean.length < 2 || clean.length > 32) return false
        if (clean in KNOWN_FIELD_LABELS || clean in GENERIC_MERCHANT_BLACKLIST) return false
        if (clean.all { it.isDigit() || it == '.' || it == '-' || it == ':' }) return false
        if (AMOUNT_OR_POINTS_MERCHANT_NOISE_REGEX.matches(clean) || REWARD_POINTS_NOISE_REGEX.matches(clean)) return false
        if (isPromoOrNotificationSentenceNoise(clean)) return false
        if (clean.startsWith("立即领取") || clean.startsWith("点击领取") || clean.startsWith("去领取")) return false
        if (clean.startsWith("202") && clean.contains(":")) return false
        if (Regex("""^(?:\d{2,4}年)?\d{1,2}月\d{1,2}日""").containsMatchIn(clean)) return false
        if (clean.startsWith("使用") || clean.startsWith("通过") || clean.startsWith("付款金额") || clean.startsWith("狂降")) return false
        if (clean.contains(".png") || clean.contains(".jpg") || clean.contains("%3E") || clean.contains("****")) return false
        if (clean.contains("免密支付") || clean.contains("信用卡") || clean.contains("储蓄卡") ||
            clean.contains("借记卡") || clean.contains("银行卡") || clean.contains("尾号") || clean.endsWith("银行")
        ) return false
        if (clean.contains("付款方式") || clean.contains("支付方式") || clean.contains("扣款方式") ||
            clean.contains("给商家对账") || clean.contains("出示给商家") ||
            clean.contains("返回商家") || clean.contains("返回商户") || clean.contains("返回应用") ||
            clean.contains("立减") || clean.contains("优惠券") || clean.contains("满减券") || clean.contains("抵扣券") || clean.contains("消费券") || clean.contains("红包抵扣")
        ) return false
        if (clean.contains("商品总价") || clean.contains("订单金额") || clean.contains("实付款") || clean.contains("实付") || clean.contains("已优惠")) return false
        if (Regex("""(?:[×xX＊*]\s*\d+|\d+\s*(?:杯|份|件|个|盒|袋|瓶|罐|串|碗|桶))$""").containsMatchIn(clean)) return false
        if (clean.startsWith("取餐码") || clean.startsWith("取茶号") || clean.startsWith("取单号") ||
            clean.startsWith("前方还有") || clean.startsWith("请取餐") || clean.startsWith("请尽快取餐") ||
            clean.startsWith("已完成") || clean.startsWith("感谢光临") ||
            clean.contains("已制作完成") || clean.contains("放入取餐柜")
        ) return false
        val merchantNoiseBlacklist = setOf(
            "门卫代收", "退货包运费", "退货包运费保障中", "退货包运费已失效", "正品险", "7天价保",
            "7天无理由退货", "下单店铺在直播中", "直播中", "先用后付", "分享商品", "申请退款",
            "售后详情", "钱款去向", "联系商家", "购后小助手", "查看使用说明书", "立享低价",
            "交易提醒", "动账提醒", "消费提醒", "账单提醒", "退款提醒", "退款通知", "退单通知",
            "入账提醒", "扣款提醒", "支付提醒", "服务通知", "消息通知",
            "制作中", "待取餐", "请取餐", "商家已接单", "门店自取", "已完成"
        )
        if (clean in merchantNoiseBlacklist) return false
        return true
    }

    /**
     * 对标 iCost 模板记录格式：
     * 包含【原价 · 优惠了多少 · 实扣多少】+ 商品说明 + 支付方式
     */
    private fun buildCleanNote(
        goodsValue: String,
        payMethodVal: String,
        statusValue: String,
        priceBreakdown: PriceBreakdownInfo,
        strippedText: String
    ): String {
        val parts = mutableListOf<String>()
        if (goodsValue.isNotBlank() && goodsValue.length <= 36) {
            parts.add(goodsValue)
        }
        if (payMethodVal.isNotBlank() && payMethodVal.length <= 24) {
            parts.add(payMethodVal)
        }
        val detailSuffix = parts.joinToString(" · ")

        if (priceBreakdown.hasMedicalInsurance) {
            val med = priceBreakdown.medicalBreakdown
            return DedicatedFundManager.formatStructuredMedicalNote(
                originalCostCents = priceBreakdown.originalPriceCents,
                poolSubsidyCents = med.poolSubsidyCents,
                personalAccountCents = med.personalAccountCents,
                unspecifiedMedicalCents = med.unspecifiedMedicalCents,
                commercialDiscountCents = priceBreakdown.commercialDiscountCents,
                cashSelfPayCents = if (priceBreakdown.isPureMedicalInsurance) 0L else priceBreakdown.actualPaidCents,
                tailSummary = detailSuffix
            ).take(140)
        }

        val origStr = String.format(Locale.CHINA, "%.2f", priceBreakdown.originalPriceCents / 100.0)
        val discStr = String.format(Locale.CHINA, "%.2f", priceBreakdown.discountCents / 100.0)
        val paidStr = String.format(Locale.CHINA, "%.2f", priceBreakdown.actualPaidCents / 100.0)
        val templateHeader = "原价¥$origStr · 优惠¥$discStr · 实扣¥$paidStr"

        return if (detailSuffix.isNotBlank()) {
            "$templateHeader | $detailSuffix".take(96)
        } else {
            templateHeader
        }
    }

    private fun inferBankNameFromSourceOrText(
        sourceAppPackage: String,
        rawText: String,
        strippedText: String
    ): String {
        val combined = "$sourceAppPackage | $rawText | $strippedText".lowercase(Locale.ROOT)
        return when {
            combined.contains("cmb.pb") || combined.contains("com.cmblife") ||
                combined.contains("cmbchina") || combined.contains("招商银行") || combined.contains("招行") || combined.contains("掌上生活") -> "招商银行"
            combined.contains("icbc") || combined.contains("工商银行") || combined.contains("工行") -> "工商银行"
            combined.contains("com.chinamworld.bocmbci") || combined.contains("中国银行") || combined.contains("中行") -> "中国银行"
            combined.contains("com.chinamworld") || combined.contains("ccb") || combined.contains("建设银行") || combined.contains("建行") -> "建设银行"
            combined.contains("abchina") || combined.contains("农业银行") || combined.contains("农行") -> "农业银行"
            combined.contains("bankcomm") || combined.contains("交通银行") || combined.contains("交行") -> "交通银行"
            combined.contains("psbc") || combined.contains("邮储银行") || combined.contains("邮政储蓄银行") || combined.contains("邮储") -> "邮储银行"
            combined.contains("pingan") || combined.contains("平安银行") || combined.contains("平安信用卡") -> "平安银行"
            combined.contains("spdb") || combined.contains("浦发银行") || combined.contains("浦发") -> "浦发银行"
            combined.contains("citic") || combined.contains("中信银行") || combined.contains("中信信用卡") || combined.contains("动卡空间") -> "中信银行"
            combined.contains("cib") || combined.contains("兴业银行") || combined.contains("兴业信用卡") -> "兴业银行"
            combined.contains("cmbc") || combined.contains("民生银行") || combined.contains("民生信用卡") -> "民生银行"
            combined.contains("cebbank") || combined.contains("光大银行") || combined.contains("光大信用卡") -> "光大银行"
            combined.contains("cgb") || combined.contains("广发银行") || combined.contains("广发信用卡") -> "广发银行"
            else -> ""
        }
    }

    private fun normalizeMerchantForRefundMatch(rawMerchant: String): String {
        return rawMerchant.trim()
            .removePrefix("财付通-")
            .removePrefix("支付宝-")
            .removePrefix("微信支付-")
            .removePrefix("快捷支付-")
            .removePrefix("银联-")
            .replace(Regex("""[(（][^()（）]{1,18}[)）]$"""), "")
            .trim()
    }

    private fun findBestMatchingExpenseForRefund(
        recentExpenses: List<TransactionEntity>,
        orderKey: String,
        extractedTxNo: String,
        extractedMerchantOrderNo: String,
        targetCnyCents: Long,
        occurredAtMillis: Long,
        extractedMerchant: String,
        receiveWalletId: Long?
    ): TransactionEntity? {
        if (recentExpenses.isEmpty()) return null
        val incomingKeys = listOf(orderKey, extractedTxNo, extractedMerchantOrderNo)
            .map { it.trim() }
            .filter { it.isNotEmpty() }
        if (incomingKeys.isNotEmpty()) {
            recentExpenses.firstOrNull { exp ->
                val expKeys = listOf(exp.orderKey, exp.transactionNo, exp.merchantOrderNo)
                    .map { it.trim() }
                    .filter { it.isNotEmpty() }
                incomingKeys.any { it in expKeys }
            }?.let { return it }
        }

        val genericRefundMerchants = setOf(
            "", "日常商户", "商户退款", "微信支付", "微信", "支付宝", "财付通", "云闪付"
        )
        val normRefundMerchant = normalizeMerchantForRefundMatch(extractedMerchant)
        val refundMerchantIsGeneric = normRefundMerchant in genericRefundMerchants

        val candidates = recentExpenses.filter { exp ->
            if (exp.amountCnyCents != targetCnyCents) return@filter false
            if (exp.timestamp > occurredAtMillis + 86_400_000L) return@filter false
            val normExpMerchant = normalizeMerchantForRefundMatch(exp.merchant)
            val expMerchantIsGeneric = normExpMerchant in genericRefundMerchants
            if (refundMerchantIsGeneric || expMerchantIsGeneric) {
                true
            } else {
                normExpMerchant.contains(normRefundMerchant, ignoreCase = true) ||
                    normRefundMerchant.contains(normExpMerchant, ignoreCase = true) ||
                    exp.merchant.contains(extractedMerchant, ignoreCase = true) ||
                    extractedMerchant.contains(exp.merchant, ignoreCase = true)
            }
        }
        if (candidates.isEmpty()) return null

        return candidates.sortedWith(
            compareByDescending<TransactionEntity> { (it.amountCnyCents - it.refundedAmountCents) >= targetCnyCents }
                .thenByDescending { receiveWalletId != null && it.sourceWalletId == receiveWalletId }
                .thenBy { kotlin.math.abs(occurredAtMillis - it.timestamp) }
        ).first()
    }

    private fun defaultCategoryForType(type: TransactionType): String = when (type) {
        TransactionType.EXPENSE -> "餐饮"
        TransactionType.INCOME -> "其他"
        TransactionType.TRANSFER -> "内部转账"
        TransactionType.REPAYMENT -> "信用还款"
        TransactionType.REFUND_OFFSET -> "退款入账"
        TransactionType.LOAN_IN -> "借入"
        TransactionType.LOAN_OUT -> "借出"
    }
}
