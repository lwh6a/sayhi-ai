package dev.sayhi.agent.platform.billing;

import dev.sayhi.agent.api.TokenUsage;
import dev.sayhi.agent.api.control.HubOverview;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

@Service
public class PriceBook {
    private final JdbcTemplate db;

    public PriceBook(JdbcTemplate db) {
        this.db = db;
    }

    /** 每百万 Token 的美元单价，按当前价格表估算，不用会话累计推算账单。 */
    public record Price(String modelId, BigDecimal input, BigDecimal output, BigDecimal cacheRead, BigDecimal cacheWrite) {
        public BigDecimal estimate(TokenUsage tokens) {
            return input.multiply(BigDecimal.valueOf(tokens.input()))
                    .add(output.multiply(BigDecimal.valueOf(tokens.output())))
                    .add(cacheRead.multiply(BigDecimal.valueOf(tokens.cacheRead())))
                    .add(cacheWrite.multiply(BigDecimal.valueOf(tokens.cacheWrite())))
                    .movePointLeft(6);
        }
    }

    public record Charge(String role, String modelId, long steps, TokenUsage tokens, BigDecimal cost,
                         long unconfirmedSteps) {}
    public record Bill(long tokens, long unpricedTokens, BigDecimal cost, List<Charge> charges, long unconfirmedSteps) {}

    public Map<String, Price> prices() {
        var result = new LinkedHashMap<String, Price>();
        db.query("SELECT * FROM platform_model_price ORDER BY model_id", rs -> {
            var price = new Price(rs.getString("model_id"), rs.getBigDecimal("input_rate"), rs.getBigDecimal("output_rate"),
                    rs.getBigDecimal("cache_read_rate"), rs.getBigDecimal("cache_write_rate"));
            result.put(price.modelId(), price);
        });
        return result;
    }

    @Transactional
    public void save(Price price) {
        if (price.modelId() == null || price.modelId().length() > 320 || !price.modelId().matches("[^/\\s]+/\\S+")) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "请填写 provider/model 格式的模型标识");
        }
        for (BigDecimal rate : new BigDecimal[]{price.input(), price.output(), price.cacheRead(), price.cacheWrite()}) {
            if (rate == null || rate.signum() < 0 || rate.scale() > 6 || rate.precision() - rate.scale() > 12) {
                throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "请填写四项非负单价，最多保留六位小数");
            }
        }
        if (prices().containsKey(price.modelId())) {
            db.update("""
                    UPDATE platform_model_price SET input_rate=?,output_rate=?,cache_read_rate=?,cache_write_rate=?
                    WHERE model_id=?
                    """, price.input(), price.output(), price.cacheRead(), price.cacheWrite(), price.modelId());
        } else {
            db.update("""
                    INSERT INTO platform_model_price(model_id,input_rate,output_rate,cache_read_rate,cache_write_rate)
                    VALUES (?,?,?,?,?)
                    """, price.modelId(), price.input(), price.output(), price.cacheRead(), price.cacheWrite());
        }
    }

    public Bill estimate(List<HubOverview.Usage> usage) {
        var prices = prices();
        var charges = new ArrayList<Charge>();
        long total = 0, unpriced = 0, unconfirmed = 0;
        BigDecimal amount = BigDecimal.ZERO;
        for (var row : usage) {
            String model = row.provider() == null || row.provider().isBlank() || row.model() == null || row.model().isBlank()
                    ? "" : row.provider() + "/" + row.model();
            Price price = prices.get(model);
            BigDecimal cost = price == null ? null : price.estimate(row.tokens());
            total += row.tokens().getTotal();
            unconfirmed += row.unconfirmedSteps();
            if (cost == null) unpriced += row.tokens().getTotal();
            else amount = amount.add(cost);
            charges.add(new Charge(row.role(), model, row.steps(), row.tokens(), cost, row.unconfirmedSteps()));
        }
        return new Bill(total, unpriced, amount, charges, unconfirmed);
    }
}
