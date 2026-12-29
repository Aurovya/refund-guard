package com.mirror.agent.aftersale.store;

import com.mirror.agent.aftersale.model.ShopOrder;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.util.List;

@Repository
@RequiredArgsConstructor
public class OrderStore {

    private final JdbcTemplate jdbcTemplate;

    public int countByMerchant(String merchantId) {
        Integer count = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM shop_orders WHERE merchant_id = ?",
                Integer.class,
                merchantId);
        return count == null ? 0 : count;
    }

    public List<ShopOrder> listOrders(String merchantId) {
        return jdbcTemplate.query("""
                        SELECT order_no, merchant_id, buyer_nick, item_title, item_category,
                               paid_amount_fen, refunded_amount_fen, order_status, logistics_status,
                               is_unpacked, paid_at, delivered_at
                        FROM shop_orders
                        WHERE merchant_id = ?
                        ORDER BY order_no ASC
                        """,
                (rs, rowNum) -> mapOrder(rs),
                merchantId);
    }

    public ShopOrder findOrder(String merchantId, String orderNo) {
        List<ShopOrder> rows = jdbcTemplate.query("""
                        SELECT order_no, merchant_id, buyer_nick, item_title, item_category,
                               paid_amount_fen, refunded_amount_fen, order_status, logistics_status,
                               is_unpacked, paid_at, delivered_at
                        FROM shop_orders
                        WHERE merchant_id = ? AND order_no = ?
                        """,
                (rs, rowNum) -> mapOrder(rs),
                merchantId, orderNo);
        return rows.isEmpty() ? null : rows.getFirst();
    }

    public ShopOrder findOrderForUpdate(String merchantId, String orderNo) {
        List<ShopOrder> rows = jdbcTemplate.query("""
                        SELECT order_no, merchant_id, buyer_nick, item_title, item_category,
                               paid_amount_fen, refunded_amount_fen, order_status, logistics_status,
                               is_unpacked, paid_at, delivered_at
                        FROM shop_orders
                        WHERE merchant_id = ? AND order_no = ?
                        FOR UPDATE
                        """,
                (rs, rowNum) -> mapOrder(rs),
                merchantId, orderNo);
        return rows.isEmpty() ? null : rows.getFirst();
    }

    public void insertIgnore(ShopOrder order) {
        jdbcTemplate.update("""
                        INSERT IGNORE INTO shop_orders
                        (order_no, merchant_id, buyer_nick, item_title, item_category,
                         paid_amount_fen, refunded_amount_fen, order_status, logistics_status,
                         is_unpacked, paid_at, delivered_at)
                        VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                        """,
                order.orderNo(),
                order.merchantId(),
                order.buyerNick(),
                order.itemTitle(),
                order.itemCategory(),
                order.paidAmountFen(),
                order.refundedAmountFen(),
                order.orderStatus(),
                order.logisticsStatus(),
                order.unpacked() ? 1 : 0,
                Timestamp.valueOf(order.paidAt()),
                order.deliveredAt() == null ? null : Timestamp.valueOf(order.deliveredAt()));
    }

    /**
     * 在事务内原子扣减订单可退余额并推进订单退款状态，超出实付金额则拒绝更新（返回 false）。
     */
    public boolean applyRefund(String merchantId, String orderNo, int refundAmountFen) {
        if (refundAmountFen <= 0) {
            return false;
        }
        int updated = jdbcTemplate.update("""
                        UPDATE shop_orders
                        SET refunded_amount_fen = refunded_amount_fen + ?,
                            order_status = CASE
                                WHEN refunded_amount_fen + ? >= paid_amount_fen THEN 'REFUNDED'
                                ELSE 'PARTIAL_REFUNDED'
                            END,
                            updated_at = NOW()
                        WHERE merchant_id = ?
                          AND order_no = ?
                          AND refunded_amount_fen + ? <= paid_amount_fen
                        """,
                refundAmountFen, refundAmountFen, merchantId, orderNo, refundAmountFen);
        return updated == 1;
    }

    private static ShopOrder mapOrder(ResultSet rs) throws SQLException {
        Timestamp paidTs = rs.getTimestamp("paid_at");
        Timestamp deliveredTs = rs.getTimestamp("delivered_at");
        return new ShopOrder(
                rs.getString("order_no"),
                rs.getString("merchant_id"),
                rs.getString("buyer_nick"),
                rs.getString("item_title"),
                rs.getString("item_category"),
                rs.getInt("paid_amount_fen"),
                rs.getInt("refunded_amount_fen"),
                rs.getString("order_status"),
                rs.getString("logistics_status"),
                rs.getInt("is_unpacked") != 0,
                paidTs == null ? null : paidTs.toLocalDateTime(),
                deliveredTs == null ? null : deliveredTs.toLocalDateTime()
        );
    }
}
