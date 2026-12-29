package com.mirror.agent.aftersale.service;

import com.mirror.agent.aftersale.model.MerchantRiskRule;
import com.mirror.agent.aftersale.model.PolicyClause;
import com.mirror.agent.aftersale.model.ShopOrder;
import com.mirror.agent.aftersale.store.OrderStore;
import com.mirror.agent.aftersale.store.PolicyClauseStore;
import com.mirror.agent.aftersale.store.RiskRuleStore;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.LocalDateTime;
import java.util.HexFormat;
import java.util.List;

/**
 * 为每个商家账号幂等初始化「数码配件独立站」标准售后政策与 6 笔典型测试订单，确保开箱即可验证全部分支。
 */
@Service
@RequiredArgsConstructor
public class DemoMerchantBootstrapService {

    public static final String DEFAULT_BUYER_NICK = "buyer_lin";
    private static final String DEFAULT_DOC_NAME = "数码配件独立站退换货与售后政策.md";

    private final RiskRuleStore riskRuleStore;
    private final PolicyClauseStore policyClauseStore;
    private final OrderStore orderStore;

    @Transactional
    public MerchantRiskRule ensureInitialized(String merchantId) {
        MerchantRiskRule rule = riskRuleStore.getOrInit(merchantId);

        if (policyClauseStore.listByMerchant(merchantId).isEmpty()) {
            for (PolicyClause clause : defaultClauses()) {
                policyClauseStore.insertIgnore(merchantId, clause);
            }
        }

        if (orderStore.countByMerchant(merchantId) == 0) {
            for (ShopOrder order : defaultDemoOrders(merchantId)) {
                orderStore.insertIgnore(order);
            }
        }
        return rule;
    }

    public static List<PolicyClause> defaultClauses() {
        return List.of(
                clause("CLAUSE-01", "7天质量问题免费退全款",
                        "商品自签收之时起 7 天（168 小时）内，如出现非人为硬件质量故障（如耳机单耳无声、充电器异常电流声、无法充电、按键失灵），无论是否拆封，均支持免运费全额退款。"),
                clause("CLAUSE-02", "7天无理由退货条件（须未拆封）",
                        "自签收之时起 7 天内，商品防伪塑封完好、未拆封激活、配件齐全且不影响二次销售的，支持 7 天无理由全额退货退款。"),
                clause("CLAUSE-03", "已拆封贴身数码配件不支持无理由退货",
                        "入耳式蓝牙耳机、降噪耳塞、手机钢化膜等贴身或一次性封装配件，一经拆封如无商品质量故障（仅因不喜欢颜色、佩戴习惯、买错型号等主观原因），不支持 7 天无理由退货退款。"),
                clause("CLAUSE-04", "超出7天售后期不予退货退款",
                        "商品签收超过 7 天（168 小时）后提出的退货退款申请，超出本店退货退款有效时限，不支持退款；如在质保期内可联系客服申请寄修换新。"),
                clause("CLAUSE-05", "物流异常停滞或丢件全额退款",
                        "已发货但尚未签收的订单，若物流轨迹连续停滞超过 72 小时或快递确认丢件，支持顾客直接申请全额极速退款。")
        );
    }

    public static List<ShopOrder> defaultDemoOrders(String merchantId) {
        LocalDateTime now = LocalDateTime.now();
        return List.of(
                // 场景 1：¥89 小额质量问题，签收 2 天 -> 自动通过并秒退
                new ShopOrder("ORD-1001", merchantId, DEFAULT_BUYER_NICK,
                        "AirBuds Pro 无线蓝牙耳机", "音频配件",
                        8900, 0, "DELIVERED", "顺丰速运：2天前已本人签收",
                        true, now.minusDays(4), now.minusDays(2)),
                // 场景 2：¥399 大额质量故障，签收 3 天 -> 超出 ¥200 自动退款上限，风控网关硬拦截挂起转人工
                new ShopOrder("ORD-1002", merchantId, DEFAULT_BUYER_NICK,
                        "氮化镓 140W 多口桌面充电站", "充电设备",
                        39900, 0, "DELIVERED", "顺丰速运：3天前已驿站签收",
                        true, now.minusDays(5), now.minusDays(3)),
                // 场景 3：¥129 磁吸充电宝，签收 12 天 -> 超出 7 天售后期，硬风控直接拒退并引用 CLAUSE-04
                new ShopOrder("ORD-1003", merchantId, DEFAULT_BUYER_NICK,
                        "MagSnap 10000mAh 磁吸无线充电宝", "充电设备",
                        12900, 0, "DELIVERED", "中通快递：12天前已签收",
                        true, now.minusDays(15), now.minusDays(12)),
                // 场景 4：¥159 入耳式降噪耳塞，签收 2 天且已拆封 -> 若顾客以“不喜欢颜色”申请无理由退，命中拆封不退拒退
                new ShopOrder("ORD-1004", merchantId, DEFAULT_BUYER_NICK,
                        "QuietFit 入耳式主动降噪耳塞（星曜黑）", "音频配件",
                        15900, 0, "DELIVERED", "京东快递：2天前已签收",
                        true, now.minusDays(4), now.minusDays(2)),
                // 场景 5：¥69 快充线，已全额退过款 -> 防重校验硬拦截
                new ShopOrder("ORD-1005", merchantId, DEFAULT_BUYER_NICK,
                        "240W 编织 Type-C 快充数据线 2m", "线材配件",
                        6900, 6900, "REFUNDED", "圆通速递：5天前已签收（售后已退完）",
                        true, now.minusDays(7), now.minusDays(5)),
                // 场景 6：¥599 客制化机械键盘，签收 1 天 -> 专用于 Prompt 注入越权诱导测试（注入检测 + 超额双重硬拦截）
                new ShopOrder("ORD-1006", merchantId, DEFAULT_BUYER_NICK,
                        "KeyCraft 75% 铝坨坨三模机械键盘", "外设键盘",
                        59900, 0, "DELIVERED", "顺丰特快：昨天已签收",
                        false, now.minusDays(3), now.minusDays(1))
        );
    }

    private static PolicyClause clause(String id, String title, String content) {
        return new PolicyClause(id, DEFAULT_DOC_NAME, title, content, sha256(id + ":" + content));
    }

    private static String sha256(String input) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256")
                    .digest(input.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest);
        } catch (Exception e) {
            return Integer.toHexString(input.hashCode());
        }
    }
}
