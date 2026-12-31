package com.wuling.promotion;

import java.util.Comparator;
import java.util.List;
import java.util.Set;
import java.util.function.ToIntFunction;

public record PromotionRule(String identity, String name, int firstRateBps, int repeatRateBps,
                            long regionReward, int dividendRateBps, long price, int discountBps) {
    public static final List<String> LEVELS = List.of("TOURIST", "VIP", "AMBASSADOR", "PRINCIPAL");
    public static final Set<String> STORES = Set.of("STORE_IN_STORE", "STORE_STANDARD");
    public static final Set<String> PARTNERS = Set.of("PARTNER_COUNTY", "PARTNER_DISTRICT", "PARTNER_CITY", "PARTNER_PROVINCE");
    public static final Set<String> DIVIDEND_IDENTITIES = Set.of("PARTNER_COUNTY", "PARTNER_DISTRICT", "PARTNER_CITY",
            "PARTNER_PROVINCE", "AMBASSADOR", "PRINCIPAL");

    public record Resolved(PromotionRule first, PromotionRule repeat, long regionalReward, PromotionRule dividend) {}

    static Resolved resolve(List<PromotionRule> identities, PromotionRule none) {
        PromotionRule first = highest(identities, PromotionRule::firstRateBps, none);
        PromotionRule repeat = highest(identities, PromotionRule::repeatRateBps, none);
        PromotionRule dividend = highest(identities.stream().filter(rule -> DIVIDEND_IDENTITIES.contains(rule.identity())).toList(),
                PromotionRule::dividendRateBps, none);
        long regionalReward = identities.stream().filter(rule -> PARTNERS.contains(rule.identity()))
                .mapToLong(PromotionRule::regionReward).max().orElse(0);
        return new Resolved(first, repeat, regionalReward, dividend.dividendRateBps() > 0 ? dividend : none);
    }

    private static PromotionRule highest(List<PromotionRule> identities, ToIntFunction<PromotionRule> rate,
                                         PromotionRule none) {
        return identities.stream().max(Comparator.comparingInt(rate)
                .thenComparing(rule -> PARTNERS.contains(rule.identity()))
                .thenComparing(PromotionRule::identity)).orElse(none);
    }
}
