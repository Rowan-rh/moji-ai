package com.moji.ai.service

import com.moji.ai.ai.AiAccountingEngine
import com.moji.ai.ai.CaptureWindowGuard
import com.moji.ai.ai.WindowContainerRole
import com.moji.ai.ai.WindowInspectionInput
import com.moji.ai.ai.WindowRejectReason
import com.moji.ai.data.local.CaptureEvidenceEntity
import com.moji.ai.data.local.TransactionEntity
import com.moji.ai.data.local.WalletEntity
import com.moji.ai.data.model.TransactionType
import com.moji.ai.data.model.WalletType
import com.moji.ai.data.repository.CompositeMedicalFusionResult
import com.moji.ai.data.repository.CompositeMedicalRecordResult
import com.moji.ai.data.repository.LedgerRepository
import com.moji.ai.data.repository.LedgerTransactionStore
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.util.Calendar
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.abs

/**
 * NERE-157 真机 117 笔账单归因的 7 类重记/方向记反/营销通知串台/列表混排穿透/脏商户清洗回归单测套件（覆盖 AC-1 至 AC-7）。
 */
class Nere157RealDeviceDedupRegressionTest {

    private lateinit var store: TestLedgerGateway
    private lateinit var uiGateway: NoopTestUiGateway
    private lateinit var aiEngine: AiAccountingEngine
    private lateinit var coordinator: CapturePipelineCoordinator

    @Before
    fun setUp() {
        store = TestLedgerGateway(
            initialWallets = listOf(
                WalletEntity(
                    id = 1L,
                    name = "微信零钱",
                    type = WalletType.DIGITAL_WALLET,
                    subTypeLabel = "微信钱包",
                    brandCode = "WECHAT",
                    balanceCents = 50_000L,
                    aliases = "微信,微信支付,零钱,微信零钱"
                ),
                WalletEntity(
                    id = 2L,
                    name = "余额宝",
                    type = WalletType.DIGITAL_WALLET,
                    subTypeLabel = "支付宝",
                    brandCode = "ALIPAY",
                    balanceCents = 100_000L,
                    aliases = "支付宝,余额宝,账户余额"
                ),
                WalletEntity(
                    id = 3L,
                    name = "招商银行储蓄卡",
                    type = WalletType.DEBIT_BANK,
                    subTypeLabel = "储蓄卡",
                    brandCode = "CMB",
                    cardLast4 = "8473",
                    balanceCents = 200_000L,
                    aliases = "招行储蓄卡,8473"
                ),
                WalletEntity(
                    id = 4L,
                    name = "招商银行信用卡",
                    type = WalletType.CREDIT,
                    subTypeLabel = "信用卡",
                    brandCode = "CMB",
                    cardLast4 = "3354",
                    balanceCents = 20_000L,
                    creditLimitCents = 1_000_000L,
                    aliases = "招行信用卡,3354"
                )
            )
        )
        uiGateway = NoopTestUiGateway()
        aiEngine = AiAccountingEngine(configManager = null, merchantMemoryManager = null)
        coordinator = CapturePipelineCoordinator(
            repository = store,
            aiEngine = aiEngine,
            uiGateway = uiGateway
        )
    }

    @Test
    fun ac1_stage2WindowDirectionAndMerchantShortName_fusesChargingZebraAndDelayedRelaySms() = runBlocking {
        // 1. 真机样本 #167 + #168：收银台「充电小斑马(1_2124)」(-¥2.00) ↔ 6.8s 后微信详情页「商户全称=商户_郭鹏」合并为 1 笔 AI_FUSED
        val tCashier = localMillis(2026, Calendar.NOVEMBER, 27, 10, 27, 56)
        val stage1Zebra = coordinator.processCapturedEventForTest(
            rawText = "支付成功 | 充电小斑马(1_2124) | ¥2.00 | 支付方式 | 微信支付 | 完成",
            packageName = "com.tencent.mm",
            captureSource = "AI_LIVE_CASHIER",
            capturedAtMillis = tCashier,
            cashierVisitId = 1L,
            verifiedActivity = "com.tencent.mm.plugin.lite.ui.WxaLiteAppTransparentLiteUI"
        )
        assertNotNull(stage1Zebra)

        val stage2ZebraDetail = coordinator.processCapturedEventForTest(
            rawText = "返回 | 充电小斑马 | 交易详情 | -2.00 | 当前状态 | 支付成功 | 商户全称 | 商户_郭鹏 | 支付方式 | 招商银行信用卡(3354) | 支付时间 | 2026-11-27 10:27:55 | 交易单号 | 4200002975202611271027552124",
            packageName = "com.tencent.mm",
            captureSource = "AI_ACCESSIBILITY",
            capturedAtMillis = tCashier + 6_800L
        )
        assertNotNull(stage2ZebraDetail)
        assertEquals(stage1Zebra!!.id, stage2ZebraDetail!!.id)
        assertEquals("AI_FUSED", stage2ZebraDetail.captureSource)
        assertEquals("充电小斑马(1_2124)", stage2ZebraDetail.merchant)
        assertEquals(4L, stage2ZebraDetail.sourceWalletId)
        assertEquals("4200002975202611271027552124", stage2ZebraDetail.orderKey)
        assertEquals(1, store.getAllTransactions().size)

        // 2. 二阶段延迟短信/iPhone转发短信晚于收银台 >15s（+95s 跨整分） + 8 分钟后点开账单页 OCR（超出旧 65s 窗口但在 10 分钟窗口内）
        val tPay2 = localMillis(2026, Calendar.NOVEMBER, 28, 14, 21, 50)
        val cashier2 = coordinator.processCapturedEventForTest(
            rawText = "支付成功 | 霸王茶姬 | ¥18.00 | 支付方式 | 微信支付 | 完成",
            packageName = "com.tencent.mm",
            captureSource = "AI_LIVE_CASHIER",
            capturedAtMillis = tPay2,
            cashierVisitId = 2L,
            verifiedActivity = "com.tencent.mm.plugin.lite.ui.WxaLiteAppTransparentLiteUI"
        )
        assertNotNull(cashier2)

        // 95 秒后 iPhone 转发短信到达（短信时间为下一分钟 14:22，早先会因 existing - incoming = -10s/-95s 落出 -15s 下限而双记）
        val relaySms = coordinator.processCapturedEventForTest(
            rawText = "来自 iPhone • 招商银行 | 您尾号3354的招行信用卡11月28日14:22在财付通-霸王茶姬消费人民币18.00元",
            packageName = "com.oplus.mms",
            captureSource = "AI_NOTIFICATION",
            capturedAtMillis = tPay2 + 95_000L
        )
        assertNotNull(relaySms)
        assertEquals(cashier2!!.id, relaySms!!.id)
        assertEquals(4L, relaySms.sourceWalletId)

        // 8 分钟后再收到或点开银行/微信详情页触发 OCR -> 在 10 分钟支付通道窗口内融合为同 1 笔
        val lateOcrDetail = coordinator.processCapturedEventForTest(
            rawText = "账单详情 | 霸王茶姬(高新店) | -18.00 | 当前状态 | 支付成功 | 商品 | 伯牙绝弦大杯 | 支付方式 | 招商银行信用卡(3354) | 支付时间 | 2026-11-28 14:21:49 | 交易单号 | 4200002975202611281421498877",
            packageName = "com.tencent.mm",
            captureSource = "AI_OCR",
            capturedAtMillis = tPay2 + 8 * 60_000L
        )
        assertNotNull(lateOcrDetail)
        assertEquals(cashier2.id, lateOcrDetail!!.id)
        assertEquals("4200002975202611281421498877", lateOcrDetail.orderKey)
        assertEquals("Total recorded bills must be strictly 2 (1 Zebra + 1 Chagee)", 2, store.getAllTransactions().size)
    }

    @Test
    fun ac1_ocrNearOrderKeyAndMeituanElemeCrossChannelAndDayOnlyBankTime_fuseCleanly() = runBlocking {
        // 1. AI_OCR 长单号（≥14位）形近字符容错（0/O、1/I、8/B，编辑距离 ≤2）
        val tOcr = localMillis(2026, Calendar.NOVEMBER, 29, 12, 10, 30)
        val ocrFirst = coordinator.processCapturedEventForTest(
            rawText = "账单详情 | 瑞幸咖啡 | -9.90 | 当前状态 | 支付成功 | 支付方式 | 招商银行信用卡(3354) | 支付时间 | 2026-11-29 12:10:30 | 交易单号 | 42000029752026112912I03O998B",
            packageName = "com.tencent.mm",
            captureSource = "AI_OCR",
            capturedAtMillis = tOcr + 5_000L
        )
        assertNotNull(ocrFirst)

        val cleanAccessibilityLater = coordinator.processCapturedEventForTest(
            rawText = "账单详情 | 瑞幸咖啡 | -9.90 | 当前状态 | 支付成功 | 商品 | 生椰拿铁 | 支付方式 | 招商银行信用卡(3354) | 支付时间 | 2026-11-29 12:10:30 | 交易单号 | 4200002975202611291210309988",
            packageName = "com.tencent.mm",
            captureSource = "AI_ACCESSIBILITY",
            capturedAtMillis = tOcr + 4 * 60_000L
        )
        assertNotNull(cleanAccessibilityLater)
        assertEquals(ocrFirst!!.id, cleanAccessibilityLater!!.id)
        assertEquals("OCR typo orderKey must be calibrated to clean transactionNo", "4200002975202611291210309988", cleanAccessibilityLater.orderKey)
        assertEquals(1, store.getAllTransactions().size)

        // 2. 美团外卖 (com.sankuai.meituan.takeoutnew) ↔ 微信支付账单跨通道融合
        val tMeituan = localMillis(2026, Calendar.NOVEMBER, 29, 18, 5, 10)
        val meituanOrder = coordinator.processCapturedEventForTest(
            rawText = "订单详情 | 老乡鸡(科技路店) | 农家小炒肉套餐 ×1 | 实付 ¥26.80 | 订单号码 | 480192837465019283 | 下单时间 | 2026-11-29 18:05:06 | 支付方式 | 微信支付",
            packageName = "com.sankuai.meituan.takeoutnew",
            captureSource = "AI_ACCESSIBILITY",
            capturedAtMillis = tMeituan
        )
        val wechatForMeituan = coordinator.processCapturedEventForTest(
            rawText = "账单详情 | 美团平台商户 | -26.80 | 当前状态 | 支付成功 | 支付方式 | 招商银行信用卡(3354) | 支付时间 | 2026-11-29 18:05:10 | 交易单号 | 4200002975202611291805103344",
            packageName = "com.tencent.mm",
            captureSource = "AI_ACCESSIBILITY",
            capturedAtMillis = tMeituan + 5 * 60_000L
        )
        assertNotNull(meituanOrder)
        assertEquals("480192837465019283", meituanOrder!!.orderKey)
        assertNotNull(wechatForMeituan)
        assertEquals(meituanOrder.id, wechatForMeituan!!.id)
        assertEquals("480192837465019283", wechatForMeituan.orderKey)
        assertEquals(4L, wechatForMeituan.sourceWalletId)
        assertEquals(2, store.getAllTransactions().size)

        // 3. 饿了么 (me.ele) ↔ 支付宝账单跨通道融合
        val tEleme = localMillis(2026, Calendar.NOVEMBER, 30, 12, 30, 20)
        val alipayForEleme = coordinator.processCapturedEventForTest(
            rawText = "账单详情 | 饿了么 | -22.50 | 交易成功 | 收款方全称 | 上海拉扎斯信息科技有限公司 | 付款方式 | 招商银行信用卡(3354) | 创建时间 | 2026-11-30 12:30:20 | 订单号 | 2026113022001483920111223344",
            packageName = "com.eg.android.AlipayGphone",
            captureSource = "AI_ACCESSIBILITY",
            capturedAtMillis = tEleme
        )
        val elemeOrder = coordinator.processCapturedEventForTest(
            rawText = "订单详情 | 袁记云饺(高新店) | 鲜虾蟹籽云吞 ×1 | 实付 ¥22.50 | 订单号 | 8029384756102938475 | 下单时间 | 2026-11-30 12:30:15 | 支付方式 | 支付宝",
            packageName = "me.ele",
            captureSource = "AI_ACCESSIBILITY",
            capturedAtMillis = tEleme + 6 * 60_000L
        )
        assertNotNull(alipayForEleme)
        assertNotNull(elemeOrder)
        assertEquals(alipayForEleme!!.id, elemeOrder!!.id)
        assertTrue(elemeOrder.merchant.contains("袁记云饺"))
        assertEquals(3, store.getAllTransactions().size)

        // 4. 无月份银行时间格式：18日12时28分 / 02日18:05 + 跨月凌晨收到上月末 30日23:58
        val refDec02 = localMillis(2026, Calendar.DECEMBER, 2, 18, 10, 0)
        val parsedCnDay = AiAccountingEngine.extractOccurredTimeMillis(
            text = "【建设银行】您尾号8473储蓄卡18日12时28分消费人民币35.00元",
            referenceMillis = localMillis(2026, Calendar.NOVEMBER, 18, 12, 30, 0)
        )
        assertEquals(localMillis(2026, Calendar.NOVEMBER, 18, 12, 28, 0), parsedCnDay)

        val parsedColonDay = AiAccountingEngine.extractOccurredTimeMillis(
            text = "【工商银行】您尾号8473账户02日18:05快捷支付支出20.00元",
            referenceMillis = refDec02
        )
        assertEquals(localMillis(2026, Calendar.DECEMBER, 2, 18, 5, 0), parsedColonDay)

        val crossMonthRef = localMillis(2026, Calendar.DECEMBER, 1, 0, 1, 5)
        val parsedCrossMonth = AiAccountingEngine.extractOccurredTimeMillis(
            text = "【农业银行】您尾号8473卡30日23:58消费人民币15.00元",
            referenceMillis = crossMonthRef
        )
        assertEquals(localMillis(2026, Calendar.NOVEMBER, 30, 23, 58, 0), parsedCrossMonth)
    }

    @Test
    fun ac1_counterexamples_distinctSamePlatformOrderNosCardTailsAndVisitTags_recordIndependently() = runBlocking {
        val tBase = localMillis(2026, Calendar.DECEMBER, 2, 9, 0, 0)

        // 反例 1：不同同平台交易单号的两笔连续同金额消费 -> 必须入账 2 笔
        val wx1 = coordinator.processCapturedEventForTest(
            rawText = "账单详情 | 瑞幸咖啡 | -9.90 | 当前状态 | 支付成功 | 支付方式 | 招商银行信用卡(3354) | 支付时间 | 2026-12-02 09:00:05 | 交易单号 | 4200002975202612020900050001",
            packageName = "com.tencent.mm",
            captureSource = "AI_ACCESSIBILITY",
            capturedAtMillis = tBase + 5_000L
        )
        val wx2 = coordinator.processCapturedEventForTest(
            rawText = "账单详情 | 瑞幸咖啡 | -9.90 | 当前状态 | 支付成功 | 支付方式 | 招商银行信用卡(3354) | 支付时间 | 2026-12-02 09:01:10 | 交易单号 | 4200002975202612020900050002",
            packageName = "com.tencent.mm",
            captureSource = "AI_OCR",
            capturedAtMillis = tBase + 70_000L
        )
        assertNotNull(wx1)
        assertNotNull(wx2)
        assertFalse(wx1!!.id == wx2!!.id)
        assertEquals(2, store.getAllTransactions().size)

        // 反例 2：不同银行卡尾号（3354 vs 8473）的两笔同金额无单号通知 -> 必须入账 2 笔
        val card1 = coordinator.processCapturedEventForTest(
            rawText = "【招商银行】您尾号3354信用卡12月02日09:10消费人民币15.00元",
            packageName = "com.android.mms",
            captureSource = "AI_NOTIFICATION",
            capturedAtMillis = tBase + 10 * 60_000L
        )
        val card2 = coordinator.processCapturedEventForTest(
            rawText = "【招商银行】您尾号8473一卡通12月02日09:11消费人民币15.00元",
            packageName = "com.android.mms",
            captureSource = "AI_NOTIFICATION",
            capturedAtMillis = tBase + 11 * 60_000L
        )
        assertNotNull(card1)
        assertNotNull(card2)
        assertFalse(card1!!.id == card2!!.id)
        assertEquals(4, store.getAllTransactions().size)

        // 反例 3：不同收银台会话 visitTag（visit=10 vs visit=11）的连续同金额真实消费 -> 必须入账 2 笔
        val visitA = coordinator.processCapturedEventForTest(
            rawText = "支付成功 | 全家便利店 | ¥6.50 | 支付方式 | 微信支付 | 完成",
            packageName = "com.tencent.mm",
            captureSource = "AI_LIVE_CASHIER",
            capturedAtMillis = tBase + 20 * 60_000L,
            cashierVisitId = 10L
        )
        val visitB = coordinator.processCapturedEventForTest(
            rawText = "支付成功 | 全家便利店 | ¥6.50 | 支付方式 | 微信支付 | 完成",
            packageName = "com.tencent.mm",
            captureSource = "AI_LIVE_CASHIER",
            capturedAtMillis = tBase + 21 * 60_000L,
            cashierVisitId = 11L
        )
        assertNotNull(visitA)
        assertNotNull(visitB)
        assertFalse(visitA!!.id == visitB!!.id)
        assertEquals(6, store.getAllTransactions().size)
    }

    @Test
    fun ac2_unclosedCashier4HourTtlAndPersistence_blocks18mAnd53mParkingReentryAndServiceReconnect() = runBlocking {
        val memoryStore = InMemoryCashierPersistence()
        val tracker1 = CashierVisitSessionTracker(memoryStore)
        val wechatCashierAct = "com.tencent.mm.plugin.lite.ui.WxaLiteAppTransparentLiteUI"

        // 真机样本 #178/#179（西安轨道交通 -¥4.50，18分钟后切回）
        val tSubway = localMillis(2026, Calendar.NOVEMBER, 28, 11, 41, 10)
        val subwayText = "支付成功 | 西安轨道交通 | ¥4.50 | 支付方式 | 招商银行信用卡(3354) | 完成"
        val firstSubway = tracker1.evaluateLiveCashierFrame(
            packageName = "com.tencent.mm",
            rawText = subwayText,
            hasExplicitOrderNo = false,
            verifiedActivity = wechatCashierAct,
            nowMillis = tSubway
        )
        assertTrue(firstSubway.shouldDispatch)
        tracker1.onExternalAppFocused("com.android.launcher")

        val reentry18Min = tracker1.evaluateLiveCashierFrame(
            packageName = "com.tencent.mm",
            rawText = subwayText,
            hasExplicitOrderNo = false,
            verifiedActivity = wechatCashierAct,
            nowMillis = tSubway + 18 * 60_000L
        )
        assertFalse("18-minute return to unclosed cashier must be blocked within 4h TTL", reentry18Min.shouldDispatch)
        assertEquals(firstSubway.visitId, reentry18Min.visitId)

        // 关闭上一次收银台后发生真机样本 #182/#183（西安乐荟里 -¥7.50，53分钟后解锁回微信 + 模拟服务后台解绑重连）
        tracker1.onCashierWindowClosedToHost()
        val tParking = localMillis(2026, Calendar.NOVEMBER, 28, 20, 20, 5)
        val parkingText = "支付成功 | 西安乐荟里 | ¥7.50 | 支付方式 | 招商银行信用卡(3354) | 完成"
        val firstParking = tracker1.evaluateLiveCashierFrame(
            packageName = "com.tencent.mm",
            rawText = parkingText,
            hasExplicitOrderNo = false,
            verifiedActivity = wechatCashierAct,
            nowMillis = tParking
        )
        assertTrue(firstParking.shouldDispatch)
        assertTrue(firstParking.visitId > firstSubway.visitId)

        // 模拟锁屏期间无障碍服务解绑并重建新实例（从持久化恢复）
        tracker1.onServiceDisconnected()
        val reconnectedTracker = CashierVisitSessionTracker(memoryStore)

        val reentry53MinAfterReconnect = reconnectedTracker.evaluateLiveCashierFrame(
            packageName = "com.tencent.mm",
            rawText = parkingText,
            hasExplicitOrderNo = false,
            verifiedActivity = wechatCashierAct,
            nowMillis = tParking + 53 * 60_000L
        )
        assertFalse("53-minute unlock after service reconnect must still block unclosed cashier", reentry53MinAfterReconnect.shouldDispatch)
        assertEquals(firstParking.visitId, reentry53MinAfterReconnect.visitId)

        // 3.5 小时仍在 4 小时 TTL 内 -> 继续静默防重
        reconnectedTracker.onExternalAppFocused("com.android.launcher")
        val reentry210Min = reconnectedTracker.evaluateLiveCashierFrame(
            packageName = "com.tencent.mm",
            rawText = parkingText,
            hasExplicitOrderNo = false,
            verifiedActivity = wechatCashierAct,
            nowMillis = tParking + 210 * 60_000L
        )
        assertFalse(reentry210Min.shouldDispatch)

        // 一旦发生新扫码 BaseScanUI 前置信号 -> 立即重置持久化会话并分配严格更大的新 visitId
        reconnectedTracker.onContainerOrRejectTransition(
            packageName = "com.tencent.mm",
            containerRole = WindowContainerRole.NON_TRANSACTION_BLOCKED,
            verifiedActivity = "com.tencent.mm.plugin.scanner.ui.BaseScanUI"
        )
        val genuineNextParking = reconnectedTracker.evaluateLiveCashierFrame(
            packageName = "com.tencent.mm",
            rawText = parkingText,
            hasExplicitOrderNo = false,
            verifiedActivity = wechatCashierAct,
            nowMillis = tParking + 215 * 60_000L
        )
        assertTrue(genuineNextParking.shouldDispatch)
        assertTrue(genuineNextParking.visitId > firstParking.visitId)
    }

    @Test
    fun ac3_cmbAndAlipayRefundsAndWechatRemittanceReceipt_fixDirectionAndFuseIntoSingleRecord() = runBlocking {
        // 1. 真机样本 #191：招行信用卡「发生退款」通知 -> 判为 REFUND_OFFSET 冲减 3354 待还负债（绝不记为支出）
        val initialCreditLiability = store.getWalletBalance(4L) // 20_000L
        val tCmbRefund = localMillis(2026, Calendar.DECEMBER, 2, 2, 13, 10)
        val cmbRefundTx = coordinator.processCapturedEventForTest(
            rawText = "信用卡通知：您尾号3354的招行信用卡发生退款，金额139.00人民币",
            packageName = "cmb.pb",
            captureSource = "AI_NOTIFICATION",
            capturedAtMillis = tCmbRefund
        )
        assertNotNull(cmbRefundTx)
        assertEquals(TransactionType.REFUND_OFFSET, cmbRefundTx!!.type)
        assertEquals(13_900L, cmbRefundTx.amountCents)
        assertEquals(4L, cmbRefundTx.targetWalletId)
        assertNull(cmbRefundTx.sourceWalletId)
        assertEquals(initialCreditLiability - 13_900L, store.getWalletBalance(4L))

        // 2. 真机样本 #186 + #187：支付宝「退款提醒 | 你收到一笔169.00元退款」+ 13s 后点开退款详情页 -> 融合为唯一 1 笔 REFUND_OFFSET
        val tAlipayRefund = localMillis(2026, Calendar.NOVEMBER, 30, 0, 46, 10)
        val refundNotif = coordinator.processCapturedEventForTest(
            rawText = "退款提醒 | 你收到一笔169.00元退款",
            packageName = "com.eg.android.AlipayGphone",
            captureSource = "AI_NOTIFICATION",
            capturedAtMillis = tAlipayRefund
        )
        assertNotNull(refundNotif)
        assertEquals(TransactionType.REFUND_OFFSET, refundNotif!!.type)
        assertEquals("商户退款", refundNotif.merchant)

        val refundDetail = coordinator.processCapturedEventForTest(
            rawText = "账单详情 | 抖音生活服务 | +169.00 | 当前状态 | 退款成功 | 退回方式 | 招商银行信用卡(3354) | 退款时间 | 2026-11-30 00:46:08 | 订单号 | 20261130220014839201690001",
            packageName = "com.eg.android.AlipayGphone",
            captureSource = "AI_ACCESSIBILITY",
            capturedAtMillis = tAlipayRefund + 13_000L
        )
        assertNotNull(refundDetail)
        assertEquals("Refund notification and refund detail must fuse into 1 record", refundNotif.id, refundDetail!!.id)
        assertEquals(TransactionType.REFUND_OFFSET, refundDetail.type)
        assertEquals("抖音生活服务", refundDetail.merchant)
        assertEquals(4L, refundDetail.targetWalletId)
        assertEquals(2, store.getAllTransactions().size)

        // 3. 真机样本 #144 + #145 & #193：微信 RemittanceDetailUI「你已收款，资金已存入零钱」无状态标签无+号 -> INCOME 绑定微信零钱，并与 7s 后转账详情融合为 1 笔
        val initialWechatBalance = store.getWalletBalance(1L) // 50_000L
        val tReceive = localMillis(2026, Calendar.DECEMBER, 2, 13, 31, 12)
        val remitGuardEval = CaptureWindowGuard.evaluateBillWindow(
            WindowInspectionInput(
                packageName = "com.tencent.mm",
                verifiedActivity = "com.tencent.mm.plugin.remittance.ui.RemittanceDetailUI",
                rawPageText = "你已收款，资金已存入零钱 | ¥24.00 | 转账时间 | 2026-12-02 13:31:05 | 收款时间 | 2026-12-02 13:31:12 | 查看零钱",
                nowMillis = tReceive
            )
        )
        assertTrue("RemittanceDetailUI receipt page must pass CaptureWindowGuard", remitGuardEval.accepted)

        val receiptStage1 = coordinator.processCapturedEventForTest(
            rawText = "你已收款，资金已存入零钱 | ¥24.00 | 转账时间 | 2026-12-02 13:31:05 | 收款时间 | 2026-12-02 13:31:12 | 查看零钱",
            packageName = "com.tencent.mm",
            captureSource = "AI_ACCESSIBILITY",
            capturedAtMillis = tReceive,
            verifiedActivity = "com.tencent.mm.plugin.remittance.ui.RemittanceDetailUI"
        )
        assertNotNull(receiptStage1)
        assertEquals(TransactionType.INCOME, receiptStage1!!.type)
        assertEquals(2_400L, receiptStage1.amountCents)
        assertEquals(1L, receiptStage1.targetWalletId)
        assertEquals("收款入账", receiptStage1.merchant)
        assertEquals(initialWechatBalance + 2_400L, store.getWalletBalance(1L))

        val receiptStage2Detail = coordinator.processCapturedEventForTest(
            rawText = "返回 | 交易详情 | +24.00 | 转账-来自阿泽 | 当前状态 | 已存入零钱 | 收款方式 | 零钱 | 转账时间 | 2026-12-02 13:31:05 | 收款时间 | 2026-12-02 13:31:12 | 转账单号 | 1000050001202612020024001331",
            packageName = "com.tencent.mm",
            captureSource = "AI_ACCESSIBILITY",
            capturedAtMillis = tReceive + 7_000L
        )
        assertNotNull(receiptStage2Detail)
        assertEquals("Receipt completion and transfer detail must fuse into 1 INCOME", receiptStage1.id, receiptStage2Detail!!.id)
        assertEquals(TransactionType.INCOME, receiptStage2Detail.type)
        assertEquals("阿泽", receiptStage2Detail.merchant)
        assertEquals("1000050001202612020024001331", receiptStage2Detail.orderKey)
        assertEquals("WeChat balance must increase ONLY ONCE by ¥24.00", initialWechatBalance + 2_400L, store.getWalletBalance(1L))
        assertEquals(3, store.getAllTransactions().size)
    }

    @Test
    fun ac4_promoCouponRedPacketUnsettledPreAuthBlocked_andConcurrentNotificationsNeverCrossContaminate() = runBlocking {
        // 1. 营销发券 / 红包到账诱导 / 碰友节活动 / 未结算预授权硬拦截（#175, #176, #184, #150, #152）
        val blockedSamples = listOf(
            Triple("cmb.pb", "活动通知 | 您的奖品“3元滴滴一网通打车券”已发放，请前往卡券中心查看", "AI_NOTIFICATION"),
            Triple("com.eg.android.AlipayGphone", "碰友节给商家送福利 | 首笔碰收款奖2元，先去0元领取", "AI_NOTIFICATION"),
            Triple("me.ele", "亲~ | 33元红包已经到账，快来打开看看吧", "AI_NOTIFICATION"),
            Triple("com.oplus.mms", "来自 iPhone • 招商银行 | 您尾号3354的信用卡于11月26日11:44预授权14500.00日元", "AI_NOTIFICATION"),
            Triple("cmb.pb", "信用卡通知 | 您尾号3354信用卡发生预授权725日元", "AI_NOTIFICATION")
        )
        for ((pkg, sample, mode) in blockedSamples) {
            assertTrue(
                "Sample must be intercepted by isNonTransactionNotificationOrPromo: $sample",
                AiAccountingEngine.isNonTransactionNotificationOrPromo(sample, pkg, mode)
            )
            assertNull(
                coordinator.processCapturedEventForTest(
                    rawText = sample,
                    packageName = pkg,
                    captureSource = mode,
                    capturedAtMillis = localMillis(2026, Calendar.DECEMBER, 1, 8, 0, 0)
                )
            )
        }
        assertEquals(0, store.getAllTransactions().size)

        // 反例验证：「预授权完成」属于真实结算扣款，必须正常放行入账！
        val settledPreAuth = "【招商银行】您尾号3354信用卡11月28日12:00预授权完成人民币688.00元"
        assertFalse(AiAccountingEngine.isNonTransactionNotificationOrPromo(settledPreAuth, "com.android.mms", "AI_NOTIFICATION"))
        val settledTx = coordinator.processCapturedEventForTest(
            rawText = settledPreAuth,
            packageName = "com.android.mms",
            captureSource = "AI_NOTIFICATION",
            capturedAtMillis = localMillis(2026, Calendar.NOVEMBER, 28, 12, 0, 5)
        )
        assertNotNull(settledTx)
        assertEquals(TransactionType.EXPENSE, settledTx!!.type)
        assertEquals(68_800L, settledTx.amountCents)
        assertEquals(4L, settledTx.sourceWalletId)

        // 2. 真机串台复现 #190：同毫秒连续到达「3元打车券通知 + 115.99元信用卡退款通知」以及「两笔独立通知」绝不通过 --- 拼接串台！
        val tBurst = localMillis(2026, Calendar.DECEMBER, 1, 8, 1, 10)
        coordinator.onRawFinancialEventCaptured(
            rawText = "专属福利 | 您的奖品“3元滴滴一网通打车券”已发放",
            packageName = "cmb.pb",
            captureSource = "AI_NOTIFICATION",
            capturedAtMillis = tBurst
        )
        coordinator.onRawFinancialEventCaptured(
            rawText = "信用卡通知：您尾号3354的招行信用卡发生退款，金额115.99人民币",
            packageName = "cmb.pb",
            captureSource = "AI_NOTIFICATION",
            capturedAtMillis = tBurst + 15L
        )
        // 再同刻投递一条无卡尾号的 3.00 元零钱收款通知，验证即使两条都入账也各自独立，绝不借用上一条的 3354 信用卡号！
        coordinator.onRawFinancialEventCaptured(
            rawText = "微信支付 | 二维码收款到账3.00元",
            packageName = "com.tencent.mm",
            captureSource = "AI_NOTIFICATION",
            capturedAtMillis = tBurst + 30L
        )
        coordinator.drainQueuedEventsForTest()

        val allTxs = store.getAllTransactions()
        assertEquals("Must have settled pre-auth + 115.99 refund + 3.00 QR income (zero fake -3.00 credit expense)", 3, allTxs.size)
        assertFalse(
            "Must NEVER fabricate a -3.00 RMB expense on card 3354",
            allTxs.any { it.type == TransactionType.EXPENSE && it.amountCents == 300L }
        )
        val refund115 = allTxs.first { it.amountCents == 11_599L }
        assertEquals(TransactionType.REFUND_OFFSET, refund115.type)
        assertEquals(4L, refund115.targetWalletId)
        val qrIncome3 = allTxs.first { it.amountCents == 300L }
        assertEquals(TransactionType.INCOME, qrIncome3.type)
        assertNull("WeChat QR notification must not borrow CMB 3354 card from adjacent notification", qrIncome3.sourceWalletId)
    }

    @Test
    fun ac5_mixedOrderListTabsAndRefundPendingStates_areStrictlyBlockedByWindowGuard() {
        val now = localMillis(2026, Calendar.NOVEMBER, 26, 19, 37, 20)
        val appBrandAct = "com.tencent.mm.plugin.appbrand.ui.AppBrandUI00"

        // 1. 真机样本 #157：同时含「我的订单」+「当前订单 / 历史订单」（或「全部 + 自取 / 外卖」）的混排列表页，即使局部出现「订单详情」也一律拦截！
        val nayukiMixedOrderList1 = "返回 | 我的订单 | 当前订单 | 历史订单 | 奈雪的茶(西安赛格店) | 订单详情 | 共1件 | 实付 ¥44.20 | 下单时间 2025-03-15 14:20:00 | 再来一单"
        val evalList1 = CaptureWindowGuard.evaluateBillWindow(
            WindowInspectionInput(
                packageName = "com.tencent.mm",
                verifiedActivity = appBrandAct,
                rawPageText = nayukiMixedOrderList1,
                nowMillis = now
            )
        )
        assertFalse(evalList1.accepted)
        assertEquals(WindowRejectReason.CHAT_FEED_OR_BILL_LIST, evalList1.reason)

        val deliveryMixedOrderList2 = "我的订单 | 全部 | 自取 | 外卖 | 霸王茶姬 | 订单详情 | 实付 ¥18.00 | 下单时间 2026-11-26 19:35:00 | 订单号 CH20261126193500"
        val evalList2 = CaptureWindowGuard.evaluateBillWindow(
            WindowInspectionInput(
                packageName = "com.tencent.mm",
                verifiedActivity = appBrandAct,
                rawPageText = deliveryMixedOrderList2,
                forceManual = true,
                nowMillis = now
            )
        )
        assertFalse(evalList2.accepted)
        assertEquals(WindowRejectReason.CHAT_FEED_OR_BILL_LIST, evalList2.reason)

        // 2. 退单申请处理中间态黑名单补齐：「订单退款中」「商家正在处理您的退款申请」「正在处理您的退款申请」
        for (pendingPhrase in listOf("订单退款中", "商家正在处理您的退款申请", "正在处理您的退款申请")) {
            val pendingPage = CaptureWindowGuard.evaluateBillWindow(
                WindowInspectionInput(
                    packageName = "com.tencent.mm",
                    verifiedActivity = appBrandAct,
                    rawPageText = "订单详情 | 奈雪的茶 | $pendingPhrase | 实付 ¥20.00 | 订单号 NY20261126191215 | 下单时间 2026-11-26 19:12:15",
                    nowMillis = now
                )
            )
            assertFalse("Refund-pending phrase '$pendingPhrase' must be rejected", pendingPage.accepted)
            assertEquals(WindowRejectReason.CLOSED_FAILED_OR_REFUND_PENDING, pendingPage.reason)
        }
    }

    @Test
    fun ac6_dirtyMerchantNamesAndCouponBannerInNote_areSanitizedCleanly() {
        val refTime = localMillis(2026, Calendar.NOVEMBER, 28, 12, 0, 0)

        // 1. 整句通知文案剥离（#172/#173/#177/#180/#185）：绝不把整句文案当成商户或商品备注
        val alipayPointsNotif = "交易提醒 | 你有一笔21.00元的支出，点击领取3个支付宝积分。"
        val parsedAlipayNotif = aiEngine.localSmartFallbackParse(
            rawText = alipayPointsNotif,
            sourceAppPackage = "com.eg.android.AlipayGphone",
            wallets = store.currentWalletsSnapshot(),
            recentExpenses = emptyList(),
            referenceMillis = refTime,
            captureMode = "AI_NOTIFICATION"
        )
        assertNotNull(parsedAlipayNotif)
        assertEquals(TransactionType.EXPENSE.name, parsedAlipayNotif!!.type)
        assertEquals(21.00, parsedAlipayNotif.amount, 0.001)
        assertEquals("支付宝", parsedAlipayNotif.merchant)
        assertFalse(parsedAlipayNotif.note.contains("积分"))

        // 2. 跨端「来自 iPhone •」前缀剥离（#152 体系）：准确抓出真实商户或干净回退，绝不抓成「来自」
        val iphoneRelayExpense = "来自 iPhone • 招商银行 | 您尾号3354的信用卡11月28日11:50在山姆会员商店消费人民币268.00元"
        val parsedRelay = aiEngine.localSmartFallbackParse(
            rawText = iphoneRelayExpense,
            sourceAppPackage = "com.oplus.mms",
            wallets = store.currentWalletsSnapshot(),
            recentExpenses = emptyList(),
            referenceMillis = refTime,
            captureMode = "AI_NOTIFICATION"
        )
        assertNotNull(parsedRelay)
        assertEquals("山姆会员商店", parsedRelay!!.merchant)

        val iphoneRelayBare = "来自 iPhone • 短信 | 您尾号3354的招行信用卡11月28日11:55消费人民币19.00元"
        val parsedRelayBare = aiEngine.localSmartFallbackParse(
            rawText = iphoneRelayBare,
            sourceAppPackage = "com.oplus.mms",
            wallets = store.currentWalletsSnapshot(),
            recentExpenses = emptyList(),
            referenceMillis = refTime,
            captureMode = "AI_NOTIFICATION"
        )
        assertNotNull(parsedRelayBare)
        assertFalse("Merchant must NEVER be '来自'", parsedRelayBare!!.merchant.contains("来自"))
        assertEquals("日常商户", parsedRelayBare.merchant)

        // 3. 收银台带金额状态串剥离（#171/#181/#192）：支付成功￥346.66 / 已支付¥23.41
        val cashierStatusWithAmt1 = "支付成功￥346.66 | 西安乐荟里 | 支付方式 | 招商银行信用卡(3354) | 完成"
        val parsedCashier1 = aiEngine.localSmartFallbackParse(
            rawText = cashierStatusWithAmt1,
            sourceAppPackage = "com.tencent.mm",
            wallets = store.currentWalletsSnapshot(),
            recentExpenses = emptyList(),
            referenceMillis = refTime,
            captureMode = "AI_LIVE_CASHIER"
        )
        assertNotNull(parsedCashier1)
        assertEquals(346.66, parsedCashier1!!.amount, 0.001)
        assertEquals("西安乐荟里", parsedCashier1.merchant)

        val cashierStatusWithAmt2 = "已支付¥23.41 | 麦当劳 | 支付方式 | 微信支付 | 完成"
        val parsedCashier2 = aiEngine.localSmartFallbackParse(
            rawText = cashierStatusWithAmt2,
            sourceAppPackage = "com.tencent.mm",
            wallets = store.currentWalletsSnapshot(),
            recentExpenses = emptyList(),
            referenceMillis = refTime,
            captureMode = "AI_LIVE_CASHIER"
        )
        assertNotNull(parsedCashier2)
        assertEquals(23.41, parsedCashier2!!.amount, 0.001)
        assertEquals("麦当劳", parsedCashier2.merchant)

        // 4. 微信公众号详情顶栏干扰词（会员 / 主页 / 服务）跳过 + 过滤「你有一个1.05元满减券待领取」领券横幅进入商品备注（#104/#146）
        val mpHeaderAndCouponBanner = "返回 | 西安轨道交通 | 会员 | 主页 | 服务 | 交易详情 | -4.50 | 当前状态 | 支付成功 | 你有一个1.05元满减券待领取 | 支付方式 | 招商银行信用卡(3354) | 支付时间 | 2026-11-28 11:41:10 | 交易单号 | 4200002975202611281141101234"
        val parsedMp = aiEngine.localSmartFallbackParse(
            rawText = mpHeaderAndCouponBanner,
            sourceAppPackage = "com.tencent.mm",
            wallets = store.currentWalletsSnapshot(),
            recentExpenses = emptyList(),
            referenceMillis = refTime,
            captureMode = "AI_ACCESSIBILITY"
        )
        assertNotNull(parsedMp)
        assertEquals(4.50, parsedMp!!.amount, 0.001)
        assertEquals("西安轨道交通", parsedMp.merchant)
        assertFalse("Coupon banner must not pollute structured note", parsedMp.note.contains("满减券"))
        assertFalse("Coupon banner must not pollute structured note", parsedMp.note.contains("待领取"))
    }

    @Test
    fun b1_sameCardSmsFiveMinutesApartAndConsecutiveRemittanceReceipts_neverSilentlySwallowed() = runBlocking {
        // 1. 相隔 5 分钟刷同一张尾号 3354 信用卡消费 10.00 元（哪怕在地铁出站后同时送达手机），正文带不同显式时间 08:10 vs 08:15 -> 必须独立入账 2 笔
        val tArrive = localMillis(2026, Calendar.DECEMBER, 2, 8, 20, 0)
        val cmbBefore = store.getWalletBalance(4L)
        val sms1 = coordinator.processCapturedEventForTest(
            rawText = "【招商银行】您账户3354于12月02日08:10在【西安地铁】消费人民币10.00元",
            packageName = "com.android.mms",
            captureSource = "AI_NOTIFICATION",
            capturedAtMillis = tArrive
        )
        val sms2 = coordinator.processCapturedEventForTest(
            rawText = "【招商银行】您账户3354于12月02日08:15在【西安地铁】消费人民币10.00元",
            packageName = "com.android.mms",
            captureSource = "AI_NOTIFICATION",
            capturedAtMillis = tArrive + 1_500L
        )
        assertNotNull(sms1)
        assertNotNull(sms2)
        assertNotEquals("Two explicit-time SMS 5 minutes apart must NOT be swallowed", sms1!!.id, sms2!!.id)
        assertEquals(cmbBefore + 2_000L, store.getWalletBalance(4L))

        // 2. 连续两笔带显式秒级时间的无单号微信 RemittanceDetailUI 转账收款（13:31:05 与 13:35:10 同收 24.00 元）-> 必须独立入账 2 笔 INCOME
        val wxBefore = store.getWalletBalance(1L)
        val tRecv1 = localMillis(2026, Calendar.DECEMBER, 2, 13, 31, 5)
        val tRecv2 = localMillis(2026, Calendar.DECEMBER, 2, 13, 35, 10)
        val remit1 = coordinator.processCapturedEventForTest(
            rawText = "你已收款，资金已存入零钱 | ￥24.00 | 转账时间 | 2026-12-02 13:31:05 | 收款时间 | 2026-12-02 13:31:06 | 查看零钱",
            packageName = "com.tencent.mm",
            captureSource = "AI_ACCESSIBILITY",
            verifiedActivity = "com.tencent.mm.plugin.remittance.ui.RemittanceDetailUI",
            capturedAtMillis = tRecv1 + 1_000L
        )
        val remit2 = coordinator.processCapturedEventForTest(
            rawText = "你已收款，资金已存入零钱 | ￥24.00 | 转账时间 | 2026-12-02 13:35:08 | 收款时间 | 2026-12-02 13:35:10 | 查看零钱",
            packageName = "com.tencent.mm",
            captureSource = "AI_ACCESSIBILITY",
            verifiedActivity = "com.tencent.mm.plugin.remittance.ui.RemittanceDetailUI",
            capturedAtMillis = tRecv2 + 1_000L
        )
        assertNotNull(remit1)
        assertNotNull(remit2)
        assertNotEquals("Consecutive RemittanceDetailUI receipts 4m05s apart must NOT be swallowed", remit1!!.id, remit2!!.id)
        assertEquals(wxBefore + 4_800L, store.getWalletBalance(1L))

        // 3. 同一应用（微信）相隔 3 分钟收到两笔无显式文本时间的同额二维码收款通知 -> 必须独立入账 2 笔
        val tQr = localMillis(2026, Calendar.DECEMBER, 2, 15, 0, 0)
        val qr1 = coordinator.processCapturedEventForTest(
            rawText = "微信收款助手 | 二维码收款到账12.00元",
            packageName = "com.tencent.mm",
            captureSource = "AI_NOTIFICATION",
            capturedAtMillis = tQr
        )
        val qr2 = coordinator.processCapturedEventForTest(
            rawText = "微信收款助手 | 二维码收款到账12.00元",
            packageName = "com.tencent.mm",
            captureSource = "AI_NOTIFICATION",
            capturedAtMillis = tQr + 3 * 60_000L
        )
        assertNotNull(qr1)
        assertNotNull(qr2)
        assertNotEquals("Same-app notifications without explicit time 3m apart must record 2 bills", qr1!!.id, qr2!!.id)
        assertEquals(6, store.getAllTransactions().size)
    }

    @Test
    fun b2_ocrOrderKeyGuard_rejectsDistinctNonSequentialAndFiveMinApartDigitKeys() = runBlocking {
        // 1. 等长全数字合法非连号单号（...0001 vs ...0003、...8301 vs ...8351）绝不因编辑距离 <=2 被误判为 OCR 误差
        assertFalse(
            CapturePipelineCoordinator.isNearOcrOrderKeyMatch(
                "4200002975202612020900050001",
                "4200002975202612020900050003",
                aIsOcr = false,
                bIsOcr = true
            )
        )
        assertFalse(
            CapturePipelineCoordinator.isNearOcrOrderKeyMatch(
                "4200002975202612020900058301",
                "4200002975202612020900058351",
                aIsOcr = true,
                bIsOcr = false
            )
        )
        // 扩展形近字符（S/5、Z/2、G/6）OCR 误识仍正常匹配
        assertTrue(
            CapturePipelineCoordinator.isNearOcrOrderKeyMatch(
                "420000297S20Z6120209000583G1",
                "4200002975202612020900058361",
                aIsOcr = true,
                bIsOcr = false
            )
        )

        val tBase = localMillis(2026, Calendar.DECEMBER, 2, 9, 0, 5)
        // 2. 非连号同平台单号（...0001 vs ...0003）相隔 20s 连续消费 -> 必须独立入账 2 笔
        val txNonSeq1 = coordinator.processCapturedEventForTest(
            rawText = "账单详情 | 全家便利店 | -8.50 | 当前状态 | 支付成功 | 支付方式 | 招商银行信用卡(3354) | 支付时间 | 2026-12-02 09:00:05 | 交易单号 | 4200002975202612020900050001",
            packageName = "com.tencent.mm",
            captureSource = "AI_ACCESSIBILITY",
            capturedAtMillis = tBase + 2_000L
        )
        val txNonSeq2 = coordinator.processCapturedEventForTest(
            rawText = "账单详情 | 全家便利店 | -8.50 | 当前状态 | 支付成功 | 支付方式 | 招商银行信用卡(3354) | 支付时间 | 2026-12-02 09:00:25 | 交易单号 | 4200002975202612020900050003",
            packageName = "com.tencent.mm",
            captureSource = "AI_OCR",
            capturedAtMillis = tBase + 22_000L
        )
        assertNotNull(txNonSeq1)
        assertNotNull(txNonSeq2)
        assertNotEquals(txNonSeq1!!.id, txNonSeq2!!.id)

        // 3. 相隔 8 分钟、单号内时间戳仅差 1 位数字（...0900050009 vs ...0908050009）且页面带明确不同秒级时间 -> 必须独立入账 2 笔
        val txMin0 = coordinator.processCapturedEventForTest(
            rawText = "账单详情 | 罗森便利店 | -6.00 | 当前状态 | 支付成功 | 支付方式 | 招商银行信用卡(3354) | 支付时间 | 2026-12-02 09:00:05 | 交易单号 | 4200002975202612020900050009",
            packageName = "com.tencent.mm",
            captureSource = "AI_ACCESSIBILITY",
            capturedAtMillis = tBase + 3_000L
        )
        val txMin8 = coordinator.processCapturedEventForTest(
            rawText = "账单详情 | 罗森便利店 | -6.00 | 当前状态 | 支付成功 | 支付方式 | 招商银行信用卡(3354) | 支付时间 | 2026-12-02 09:08:05 | 交易单号 | 4200002975202612020908050009",
            packageName = "com.tencent.mm",
            captureSource = "AI_OCR",
            capturedAtMillis = tBase + 8 * 60_000L + 3_000L
        )
        assertNotNull(txMin0)
        assertNotNull(txMin8)
        assertNotEquals(txMin0!!.id, txMin8!!.id)
        assertEquals(4, store.getAllTransactions().size)
    }

    @Test
    fun b3_b4_paidCashierWithCouponBannerForwardAfterSalesOrderAndQueueResetRace_areProtected() = runBlocking {
        val tNow = localMillis(2026, Calendar.DECEMBER, 2, 11, 20, 30)

        // 1. B3：附带「你有一个1.05元满减券待领取」横幅的「已支付¥23.41」收银台及「补偿5元优惠券已发放」的退款通知，走真实入口绝不被误杀
        val paidCashierWithCoupon = "已支付¥23.41 | 奈雪的茶(软件新城店) | 你有一个1.05元满减券待领取 | 支付方式 | 招商银行信用卡(3354) | 完成"
        assertFalse(
            AiAccountingEngine.isNonTransactionNotificationOrPromo(
                paidCashierWithCoupon,
                "com.tencent.mm",
                "AI_LIVE_CASHIER"
            )
        )
        coordinator.onRawFinancialEventCaptured(
            rawText = paidCashierWithCoupon,
            packageName = "com.tencent.mm",
            captureSource = "AI_LIVE_CASHIER",
            capturedAtMillis = tNow,
            cashierVisitId = 77L
        )

        val refundWithCompCoupon = "美团外卖 | 您的订单已退款15.00元，补偿5元优惠券已发放"
        assertFalse(
            AiAccountingEngine.isNonTransactionNotificationOrPromo(
                refundWithCompCoupon,
                "com.sankuai.meituan.takeoutnew",
                "AI_NOTIFICATION"
            )
        )
        coordinator.onRawFinancialEventCaptured(
            rawText = refundWithCompCoupon,
            packageName = "com.sankuai.meituan.takeoutnew",
            captureSource = "AI_NOTIFICATION",
            capturedAtMillis = tNow + 2_000L
        )
        coordinator.drainQueuedEventsForTest()
        assertEquals(2, store.getAllTransactions().size)
        val recordedCashier = store.getAllTransactions().first { it.amountCents == 2_341L }
        assertEquals(TransactionType.EXPENSE, recordedCashier.type)
        assertFalse(recordedCashier.note.contains("满减券"))
        val recordedRefund = store.getAllTransactions().first { it.amountCents == 1_500L }
        assertEquals(TransactionType.REFUND_OFFSET, recordedRefund.type)

        // 2. B3：含「收到商品后支持7天无理由退货退款 / 商家收到商品验货后原路退款」的正向电商订单严禁记反为退款
        val forwardOrderWithAfterSalesCopy = coordinator.processCapturedEventForTest(
            rawText = "订单详情 | 待收货 | 蓝月亮官方旗舰店 | 深层洁净洗衣液套装 ×1 | 实付款 ¥39.90 | 下单时间 | 2026-12-02 11:18:20 | 订单号码 | 480998877665544332 | 收到商品后支持7天无理由退货退款 | 商家收到商品验货后原路退款 | 支付方式 | 微信支付",
            packageName = "com.sankuai.meituan",
            captureSource = "AI_ACCESSIBILITY",
            capturedAtMillis = tNow + 5_000L
        )
        assertNotNull(forwardOrderWithAfterSalesCopy)
        assertEquals("Forward active order with after-sales policy MUST stay EXPENSE", TransactionType.EXPENSE, forwardOrderWithAfterSalesCopy!!.type)
        assertEquals("480998877665544332", forwardOrderWithAfterSalesCopy.orderKey)

        // 3. B4：队列入队后立即执行 clearAllTransactionsAndResetState 并发取消校验 -> 清空前旧事件不得写脏库，清空后新事件正常消费
        repeat(5) { idx ->
            coordinator.onRawFinancialEventCaptured(
                rawText = "【招商银行】您账户3354于12月02日11:2${idx}消费人民币${10 + idx}.00元",
                packageName = "com.android.mms",
                captureSource = "AI_NOTIFICATION",
                capturedAtMillis = tNow + 10_000L + idx * 1_000L
            )
        }
        coordinator.clearAllTransactionsAndResetState()
        coordinator.drainQueuedEventsForTest()
        assertEquals("Cleared queue must leave 0 stale transactions", 0, store.getAllTransactions().size)

        coordinator.onRawFinancialEventCaptured(
            rawText = "【招商银行】您账户3354于12月02日11:30在【肯德基】消费人民币29.50元",
            packageName = "com.android.mms",
            captureSource = "AI_NOTIFICATION",
            capturedAtMillis = tNow + 60_000L
        )
        coordinator.drainQueuedEventsForTest()
        assertEquals("Consumer must recover cleanly after reset", 1, store.getAllTransactions().size)
        assertEquals(2_950L, store.getAllTransactions().single().amountCents)
    }

    private fun localMillis(
        year: Int,
        month: Int,
        day: Int,
        hour: Int,
        minute: Int,
        second: Int
    ): Long = Calendar.getInstance().apply {
        set(year, month, day, hour, minute, second)
        set(Calendar.MILLISECOND, 0)
    }.timeInMillis

    private class InMemoryCashierPersistence : CashierSessionPersistence {
        private var current: PersistedCashierCompletionState? = null

        override fun load(): PersistedCashierCompletionState? = current

        override fun save(state: PersistedCashierCompletionState) {
            current = state
        }

        override fun clearActiveSession(keepVisitSequence: Long) {
            current = PersistedCashierCompletionState(visitSequence = keepVisitSequence)
        }
    }

    private class NoopTestUiGateway : PipelineUiGateway {
        override fun cancelNotificationForTransaction(txId: Long) = Unit
        override fun sendSilentRecordedNotification(tx: TransactionEntity, wallets: List<WalletEntity>) = Unit
        override fun sendSuspectedDuplicateNotification(
            candidateId: Long,
            tx: TransactionEntity,
            wallets: List<WalletEntity>,
            duplicateReason: String,
            matchedTransactionId: Long?
        ) = Unit
        override fun showRecordedBanner(
            statusTitle: String,
            amountText: String,
            subtitle: String,
            isIncome: Boolean,
            transactionId: Long
        ) = Unit
        override fun showSuspectedDuplicateBanner(
            amountText: String,
            subtitle: String,
            walletName: String,
            matchedTransactionId: Long?,
            onForceRecord: () -> Unit
        ) = Unit
    }

    private class TestLedgerGateway(
        initialWallets: List<WalletEntity>
    ) : PipelinePersistenceGateway, LedgerTransactionStore {
        private val txIdGen = AtomicLong(500L)
        private val evIdGen = AtomicLong(1L)
        private val wallets = initialWallets.associateBy { it.id }.toMutableMap()
        private val txs = linkedMapOf<Long, TransactionEntity>()
        private val evidences = mutableListOf<CaptureEvidenceEntity>()

        fun getWalletBalance(walletId: Long): Long = wallets.getValue(walletId).balanceCents
        fun currentWalletsSnapshot(): List<WalletEntity> = wallets.values.toList()

        override suspend fun getWalletById(id: Long): WalletEntity? = wallets[id]
        override suspend fun getAllWallets(): List<WalletEntity> = wallets.values.toList()
        override suspend fun updateWallet(wallet: WalletEntity) {
            wallets[wallet.id] = wallet
        }

        override suspend fun clearAllTransactionsAndEvidences() {
            txs.clear()
            evidences.clear()
        }

        override suspend fun getTransactionById(id: Long): TransactionEntity? = txs[id]
        override suspend fun getAllTransactions(): List<TransactionEntity> =
            txs.values.sortedByDescending { it.timestamp }

        override suspend fun findTransactionByOrderKey(orderKey: String): TransactionEntity? =
            if (orderKey.isBlank()) null else txs.values.firstOrNull { it.orderKey == orderKey }

        override suspend fun findTransactionByNo(txNo: String): TransactionEntity? =
            if (txNo.isBlank()) null else txs.values.firstOrNull { it.transactionNo == txNo }

        override suspend fun findTransactionByMerchantOrderNo(orderNo: String): TransactionEntity? =
            if (orderNo.isBlank()) null else txs.values.firstOrNull { it.merchantOrderNo == orderNo }

        override suspend fun findTransactionsByAmountAndOccurredWindow(
            amountCents: Long,
            occurredAtMillis: Long,
            toleranceMillis: Long
        ): List<TransactionEntity> = txs.values.filter {
            it.amountCents == amountCents && abs(it.timestamp - occurredAtMillis) <= toleranceMillis
        }

        override suspend fun findTransactionsByAmountAndTimeOrCapturedWindow(
            amountCents: Long,
            occurredAtMillis: Long,
            capturedAtMillis: Long,
            toleranceMillis: Long
        ): List<TransactionEntity> = txs.values.filter {
            it.amountCents == amountCents && (
                abs(it.timestamp - occurredAtMillis) <= toleranceMillis ||
                    (it.capturedAtMillis > 0L && capturedAtMillis > 0L && abs(it.capturedAtMillis - capturedAtMillis) <= toleranceMillis)
                )
        }

        override suspend fun getSplitChildrenOfExpense(parentId: Long): List<TransactionEntity> =
            txs.values.filter { it.relatedTransactionId == parentId && it.type == TransactionType.EXPENSE }

        override suspend fun getRecentRefundableExpenses(limit: Int): List<TransactionEntity> =
            txs.values.filter { it.type == TransactionType.EXPENSE }.sortedByDescending { it.timestamp }.take(limit)

        override suspend fun insertTransaction(tx: TransactionEntity): Long {
            val id = if (tx.id > 0L) tx.id else txIdGen.incrementAndGet()
            txs[id] = tx.copy(id = id)
            return id
        }

        override suspend fun updateTransaction(tx: TransactionEntity) {
            txs[tx.id] = tx
        }

        override suspend fun deleteTransaction(tx: TransactionEntity) {
            txs.remove(tx.id)
        }

        override suspend fun recordTransaction(tx: TransactionEntity): Long =
            LedgerRepository.recordSingleTransactionOnStore(this, tx)

        override suspend fun recordCompositeMedicalTransaction(
            mainTx: TransactionEntity,
            poolSubsidyCents: Long,
            personalAccountCents: Long,
            unspecifiedMedicalCents: Long,
            commercialDiscountCents: Long
        ): CompositeMedicalRecordResult = LedgerRepository.recordCompositeMedicalOnStore(
            store = this,
            mainTx = mainTx,
            poolSubsidyCents = poolSubsidyCents,
            personalAccountCents = personalAccountCents,
            unspecifiedMedicalCents = unspecifiedMedicalCents,
            commercialDiscountCents = commercialDiscountCents
        )

        override suspend fun enrichCompositeMedicalOnExistingTransaction(
            existingMainId: Long,
            enrichedCandidateMain: TransactionEntity,
            baseEnrichedFields: List<String>,
            poolSubsidyCents: Long,
            personalAccountCents: Long,
            unspecifiedMedicalCents: Long,
            commercialDiscountCents: Long
        ): CompositeMedicalFusionResult = LedgerRepository.enrichCompositeMedicalOnStore(
            store = this,
            existingMainId = existingMainId,
            enrichedCandidateMain = enrichedCandidateMain,
            baseEnrichedFields = baseEnrichedFields,
            poolSubsidyCents = poolSubsidyCents,
            personalAccountCents = personalAccountCents,
            unspecifiedMedicalCents = unspecifiedMedicalCents,
            commercialDiscountCents = commercialDiscountCents
        )

        override suspend fun updateExistingTransaction(updatedTx: TransactionEntity): Boolean =
            LedgerRepository.updateExistingTransactionOnStore(
                this,
                updatedTx,
                nowMillis = updatedTx.updatedAtMillis.takeIf { it > 0L } ?: System.currentTimeMillis()
            )

        override suspend fun undoAndDeleteTransaction(id: Long): Boolean =
            LedgerRepository.undoAndDeleteTransactionOnStore(this, id).first

        override suspend fun attachBillScreenshotIfNeeded(
            transactionId: Long,
            screenshotPath: String,
            screenshotSha256: String,
            nowMillis: Long
        ): Boolean {
            val existing = txs[transactionId] ?: return false
            if (existing.screenshotPath.isNotBlank() || screenshotPath.isBlank()) return false
            txs[transactionId] = existing.copy(
                screenshotPath = screenshotPath,
                screenshotSha256 = screenshotSha256,
                updatedAtMillis = nowMillis
            )
            return true
        }

        override suspend fun insertCaptureEvidence(evidence: CaptureEvidenceEntity): Long {
            val id = evIdGen.incrementAndGet()
            evidences.add(evidence.copy(id = id))
            return id
        }

        override suspend fun getEvidencesForTransaction(txId: Long): List<CaptureEvidenceEntity> =
            evidences.filter { it.transactionId == txId }
    }
}
