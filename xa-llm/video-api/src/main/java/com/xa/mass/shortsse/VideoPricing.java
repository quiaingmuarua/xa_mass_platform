package com.xa.mass.shortsse;

import io.swagger.v3.oas.annotations.media.Schema;
import com.xa.mass.worker.javase.Consumption.Terms;
import com.xa.mass.worker.javase.ManagedBuiltInChatHost.Failure;
import com.xa.mass.worker.javase.ModelGroups;
import java.math.BigDecimal;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Reviewed 2026-12-31, domestic online tariffs per million completion tokens.
 * Sources and reconciliation examples are in video-api/README.md. A source price
 * is used numerically as points. No account's procurement terms enter this table.
 */
public final class VideoPricing {
    private VideoPricing() {}
    static final String VERSION="ark-cn-20261231.1";
    @Schema(name="VideoTier")
    public record Tier(String base,String reference) {
        private Tier(int base,int reference) { this(Integer.toString(base),Integer.toString(reference)); }
    }
    @Schema(name="VideoTariff")
    public record Tariff(String upstreamModel, Tier standard, Tier fullHd, Tier ultraHd,boolean draft) {}
    @Schema(name="VideoCatalogue")
    public record Catalogue(String version,long definitionRevision,Map<String,Map<String,Tariff>> channels) {}

    static Catalogue catalogue(com.xa.mass.worker.javase.SupplyDefinitions.Directory d) {
        var channels=new java.util.TreeMap<String,Map<String,Tariff>>();
        d.apiProviders().forEach((id,channel)->{
            if (!channel.hasVideo()) return;
            var entries=new java.util.TreeMap<String,Tariff>();
            channel.videoMapping().forEach((actual,upstream)->{
                if (!priced(actual,upstream)) return;
                var card=CARDS.get(upstream);
                entries.put(actual,new Tariff(upstream,card.low,card.full,card.ultra,channel.supportsVideoDraft(actual)));
            });
            channels.put(id,entries);
        });
        return new Catalogue(VERSION,d.revision(),channels);
    }
    private record Card(boolean next,Tier low,Tier full,Tier ultra) {
        int seconds() { return next ? 30 : 15; }
        Tier tier(String resolution) {
            return switch (resolution) {
                case "480p","720p" -> low;
                case "1080p" -> full;
                case "4k" -> ultra;
                default -> null;
            };
        }
    }
    private static final Map<String,Card> CARDS=Map.of(
        "doubao-seedance-2-0-260128",new Card(false,new Tier(46,28),new Tier(51,31),new Tier(26,16)),
        "doubao-seedance-2-0-fast-260128",new Card(false,new Tier(37,22),null,null),
        "doubao-seedance-2-0-mini-260615",new Card(false,new Tier(23,14),null,null),
        "doubao-seedance-2-5-260628",new Card(true,new Tier(70,42),new Tier(77,46),new Tier(31,19)),
        "doubao-seedance-2-5-flash-261115",new Card(true,new Tier(46,28),null,null));

    public static boolean priced(String actual,String upstream) {
        return upstream!=null && CARDS.containsKey(upstream) && (!CARDS.containsKey(actual) || actual.equals(upstream));
    }

    // Portrait variants have the same area. The last column is 21:9.
    private static long pixels(Card card,String resolution,String ratio) {
        int[] areas=switch (resolution) {
            case "480p" -> new int[]{card.next ? 854*480 : 864*496, 752*560, 640*640, 992*432};
            case "720p" -> new int[]{1280*720,1112*834,960*960,1470*630};
            case "1080p" -> new int[]{1920*1080,1664*1248,1440*1440,2206*946};
            case "4k" -> new int[]{3840*2160,3326*2494,2880*2880,4398*1886};
            default -> throw new Failure(400,"invalid_video_request");
        };
        return switch (ratio) {
            case "16:9","9:16" -> areas[0];
            case "4:3","3:4" -> areas[1];
            case "1:1" -> areas[2];
            case "21:9" -> areas[3];
            case "adaptive" -> Math.max(Math.max(areas[0],areas[1]),Math.max(areas[2],areas[3]));
            default -> throw new Failure(400,"invalid_video_request");
        };
    }

    /** A quote contains no customer media, text, secret or supplier account details. */
    @Schema(name="VideoQuote")
    public record Quote(String version,String upstreamModel,String currency,String resolution,String ratio,
                        boolean videoInput,boolean draft,int inputSecondsLimit,int outputSecondsLimit,
                        boolean automaticDuration,long pixels,Long minimumTokens,Long estimatedTokens,
                        String unitPricePoints,UUID groupIdentity,String groupName,String multiplier,
                        String mode,String reservedPoints) {
        Quote personal() {
            // As for Messages, expose the applied label and tariff, never a private
            // provider alias or the stable group identity.
            return new Quote(version,unitPricePoints==null?null:upstreamModel,currency,resolution,ratio,videoInput,
                    draft,inputSecondsLimit,outputSecondsLimit,automaticDuration,pixels,minimumTokens,estimatedTokens,
                    unitPricePoints,null,groupName,multiplier,mode,reservedPoints);
        }
        boolean funded() { return "paid".equals(mode); }
        BigDecimal reserveUnits() { return new BigDecimal(reservedPoints).movePointRight(16); }
        BigDecimal standard(Long tokens) {
            if (unitPricePoints==null || tokens==null) return null;
            return BigDecimal.valueOf(tokens).multiply(new BigDecimal(unitPricePoints)).movePointRight(10);
        }
        BigDecimal consumption(Long tokens) {
            if ("free".equals(mode)) return BigDecimal.ZERO;
            var value=standard(tokens);
            return value==null ? null : value.multiply(new BigDecimal(multiplier)).setScale(0);
        }
    }

    static Quote quote(String model,String upstream,Map<?,?> request,Terms terms) {
        boolean reference=request.get("content") instanceof List<?> items && items.stream().anyMatch(
                item->item instanceof Map<?,?> part && "video_url".equals(part.get("type")));
        boolean draft=Boolean.TRUE.equals(request.get("draft"));
        var resolution=option(request,"resolution","720p").toLowerCase(java.util.Locale.ROOT);
        var ratio=option(request,"ratio","adaptive");
        var mode=terms.multiplierUnits()==0 ? "free" : terms.chargeCredits() ? "paid" : "observation_only";
        var card=priced(model,upstream)?CARDS.get(upstream):null;
        var tier=card==null ? null : card.tier(resolution);
        if (request.get("service_tier")!=null && !"default".equals(request.get("service_tier"))
                && !"standard".equals(request.get("service_tier"))) tier=null;
        var multiplier=ModelGroups.multiplier(terms.multiplierUnits());
        if (tier==null) {
            if ("paid".equals(mode)) throw new Failure(503,"video_price_unavailable");
            return new Quote(VERSION,upstream,"CNY",resolution,ratio,reference,draft,0,0,false,0,
                    null,null,null,terms.groupIdentity(),terms.groupName(),multiplier,mode,"0");
        }
        long area=pixels(card,resolution,ratio);
        int duration=integer(request,"duration",5);
        int frames=integer(request,"frames",0);
        if (request.get("frames")!=null) {
            if (request.get("duration")!=null || frames<1 || frames>card.seconds()*24+1)
                throw new Failure(400,"invalid_video_request");
            duration=Math.max(4,Math.min(card.seconds(),(frames+23)/24));
        }
        boolean automatic=duration==-1;
        if (automatic) duration=card.seconds();
        if (duration<4 || duration>card.seconds()) throw new Failure(400,"invalid_video_request");
        int inputLimit=reference?card.seconds():0;
        // The documented reference floors use 7,9,10,12,... combined seconds for
        // 4,5,6,7,... output seconds. They are an estimate only. The receipt wins.
        long minimum=reference ? (((5L*duration+2)/3)*24*area+512)/1024 : 0;
        // Provider inputs here are URLs or inline media. Neither is trusted duration
        // evidence. Apply the model-wide input cap once even with multiple videos.
        long estimate=Math.max(minimum,(((inputLimit+duration)*24L+1)*area+1023)/1024);
        String price=reference?tier.reference:tier.base;
        BigDecimal reserve="paid".equals(mode)
                ? BigDecimal.valueOf(estimate).multiply(new BigDecimal(price))
                        .multiply(BigDecimal.valueOf(terms.multiplierUnits())).movePointLeft(10) : BigDecimal.ZERO;
        return new Quote(VERSION,upstream,"CNY",resolution,ratio,reference,draft,inputLimit,duration,automatic,
                area,minimum,estimate,price,terms.groupIdentity(),terms.groupName(),multiplier,mode,
                reserve.stripTrailingZeros().toPlainString());
    }

    private static String option(Map<?,?> request,String key,String fallback) {
        Object value=request.get(key);
        if (value==null) return fallback;
        if (!(value instanceof String s) || !s.matches("[a-zA-Z0-9:]{1,12}")) throw new Failure(400,"invalid_video_request");
        return s;
    }
    private static int integer(Map<?,?> request,String key,int fallback) {
        var value=request.get(key);
        if(value==null) return fallback;
        if (!(value instanceof Integer n)) throw new Failure(400,"invalid_video_request");
        return n;
    }
}
