package com.wuling.promotion;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class PromotionRuleTest {
    private static final PromotionRule NONE = rule("NONE", 0, 0, 0, 0);

    @Test
    void choosesHighestRateForEachTypeWithoutAddingRates() {
        var county = rule("PARTNER_COUNTY", 2000, 200, 50, 100);
        var ambassador = rule("AMBASSADOR", 1500, 300, 0, 300);
        var result = PromotionRule.resolve(List.of(county, ambassador), NONE);
        assertThat(result.first().identity()).isEqualTo("PARTNER_COUNTY");
        assertThat(result.repeat().identity()).isEqualTo("AMBASSADOR");
        assertThat(result.regionalReward()).isEqualTo(50);
        assertThat(result.dividend().identity()).isEqualTo("AMBASSADOR");
    }

    @Test
    void resolvesDividendTieInFavorOfPartnerAndHighestRegionalReward() {
        var city = rule("PARTNER_CITY", 2000, 400, 30, 300);
        var county = rule("PARTNER_COUNTY", 2000, 200, 50, 100);
        var ambassador = rule("AMBASSADOR", 1500, 300, 0, 300);
        var result = PromotionRule.resolve(List.of(ambassador, city, county), NONE);
        assertThat(result.dividend().identity()).isEqualTo("PARTNER_CITY");
        assertThat(result.regionalReward()).isEqualTo(50);
    }

    @Test
    void noOwnerOrEligibleDividendUsesNone() {
        assertThat(PromotionRule.resolve(List.of(), NONE).first()).isSameAs(NONE);
        var vip = rule("VIP", 1000, 200, 0, 0);
        assertThat(PromotionRule.resolve(List.of(vip), NONE).dividend()).isSameAs(NONE);
    }

    private static PromotionRule rule(String identity, int first, int repeat, long region, int dividend) {
        return new PromotionRule(identity, identity, first, repeat, region, dividend, 0, 10000);
    }
}
