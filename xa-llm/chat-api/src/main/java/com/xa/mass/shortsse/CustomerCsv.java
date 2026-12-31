package com.xa.mass.shortsse;

import jakarta.servlet.http.HttpServletResponse;
import com.xa.mass.worker.javase.ManagedBuiltInChatHost.Failure;
import java.io.*;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.nio.charset.StandardCharsets;
import java.time.*;
import java.util.*;

/** Encode the complete bounded file before committing headers or waiting on a client. */
final class CustomerCsv {
    static final int MAX_ROWS = 5000;
    static final int MAX_BYTES = 4 * 1024 * 1024;
    private final HttpServletResponse response;
    private final ByteArrayOutputStream file = new ByteArrayOutputStream() {
        @Override public void write(byte[] bytes, int offset, int length) {
            if (length > MAX_BYTES - size()) throw new Failure(422,"customer_export_too_large");
            super.write(bytes, offset, length);
        }
    };
    private Writer out;
    private long rows;
    private String start, end, zone;
    private boolean delegated, gap;

    CustomerCsv(HttpServletResponse response) { this.response = response; }

    void start(UsageQueries.Boundary window, ZoneId reportZone, boolean delegated, long count, boolean gap)
            throws IOException {
        if (count > MAX_ROWS) throw new Failure(422,"customer_export_too_large");
        rows = count;
        this.delegated = delegated;
        this.gap = gap;
        zone = reportZone.getId();
        start = Instant.ofEpochMilli(window.from()).atZone(reportZone).toLocalDate().toString();
        end = Instant.ofEpochMilli(window.to()).atZone(reportZone).toLocalDate().minusDays(1).toString();
        out = new BufferedWriter(new OutputStreamWriter(file,StandardCharsets.UTF_8));
        out.write('\uFEFF');
        var header = new ArrayList<>(List.of("开始日期","结束日期","报告时区","客户 ID","客户名称"));
        if (!delegated) header.addAll(List.of("归属类型","代理商 ID","代理商名称"));
        header.addAll(List.of("请求数","成功调用","普通输入 Token","缓存读取 Token","缓存写入 Token","输出 Token",
                "对话总 Token","消费计价合计积分","其中对话简化估值积分","免费调用","未计价调用","计价不完整调用","历史未启用",
                "对话消费计价覆盖率","失败及中断已观察消费积分","统计缺口",
                "对话消费计价积分","对话实扣积分","视频任务","视频生成 Token","视频未计价任务",
                "视频消费计价积分","视频实扣积分","实扣合计积分"));
        write(header);
    }

    void row(CustomerUsage.Person user, CustomerUsage.Metrics m) throws IOException {
        var fields = new ArrayList<Object>(List.of(start,end,zone,user.id(),user.name()));
        if (!delegated) {
            Collections.addAll(fields,user.agentId() == null ? "直营" : "代理",user.agentId(),user.agentName());
        }
        String coverage = m.completed() == 0 ? null : BigDecimal.valueOf(m.valued()).movePointRight(2)
                .divide(BigDecimal.valueOf(m.completed()),4,RoundingMode.HALF_UP).stripTrailingZeros().toPlainString()+"%";
        Collections.addAll(fields,m.requests(),m.completed(),m.input(),m.cacheRead(),m.cacheWrite(),m.output(),
                m.tokens(),m.consumptionPoints(),m.estimatedPoints(),m.free(),m.unpriced(),m.incomplete(),m.legacy(),
                coverage,m.failedPoints(),gap ? "可能不完整" : "无已知缺口");
        var services=m.services();
        Collections.addAll(fields,services.messageConsumptionPoints(),services.messageDebitedPoints(),
                services.videoTasks(),services.videoTokens(),services.videoUnpriced(),services.videoConsumptionPoints(),
                services.videoDebitedPoints(),m.debitedPoints());
        write(fields);
    }

    private void write(List<?> fields) throws IOException {
        for (int i=0;i<fields.size();i++) {
            if (i>0) out.write(',');
            var field = fields.get(i);
            if (field == null) continue;
            String value = field.toString();
            String first = value.stripLeading();
            out.write('"');
            if (!first.isEmpty() && "=+-@＝＋－＠".indexOf(first.charAt(0))>=0) out.write('\'');
            out.write(value.replace("\"","\"\""));
            out.write('"');
        }
        out.write("\r\n");
    }

    void finish() throws IOException { out.flush(); }

    void send() throws IOException {
        response.setContentType("text/csv;charset=UTF-8");
        response.setHeader("Content-Disposition","attachment; filename=\"customers-"+start+"-"+end+".csv\"");
        response.setHeader("X-XA-Export-Rows",Long.toString(rows));
        response.setHeader("X-XA-Usage-Gap",Boolean.toString(gap));
        response.setContentLength(file.size());
        file.writeTo(response.getOutputStream());
    }
}
