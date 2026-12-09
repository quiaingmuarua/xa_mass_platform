package com.xa.mass.android.workerdemo;

import android.util.AtomicFile;
import android.os.Handler;
import android.os.Looper;
import com.xa.mass.worker.android.AndroidWorker;
import com.xa.mass.worker.runtime.WorkerLifecycle;
import com.xa.mass.worker.execution.WorkerEventDefinition;
import com.xa.mass.worker.execution.WorkerEventParameterResolvers;
import com.xa.mass.workerdelivery.json.Jsons;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.Set;
import java.util.function.Supplier;

/** Provider-owned registration-v1 Handler and private device evidence. */
final class AndroidRegistrationCheck {
    private final File receipts;
    private final AtomicFile ready;
    private final String group;
    private final String provider;
    private final Supplier<String> workerId;
    final String profile;

    AndroidRegistrationCheck(File directory, String packageName, String group, String provider, Supplier<String> workerId) {
        this.group = group;
        this.provider = provider;
        this.workerId = workerId;
        profile = packageName.endsWith(".lab2") ? "restricted" : "decoy";
        receipts = new File(directory, "provider-receipts.jsonl");
        ready = new AtomicFile(new File(directory, "provider-ready.json"));
        ready.delete();
        try {
            receipts.createNewFile(); // Retain earlier executions across a process restart.
        } catch (IOException error) {
            throw new UncheckedIOException(error);
        }
    }

    WorkerEventDefinition<?> definition() {
        return WorkerEventDefinition.extension("provider.registration", WorkerEventParameterResolvers.jsonMap(), this::check);
    }

    void observeConnection(AndroidWorker worker) {
        Handler handler = new Handler(Looper.getMainLooper());
        Runnable report = new Runnable() {
            @Override public void run() {
                WorkerLifecycle.Snapshot snapshot = worker.snapshot();
                if (snapshot.state() != WorkerLifecycle.State.RUNNING || snapshot.workerId() == null) return;
                if (worker.reportProperties()) prepared(snapshot.workerId());
                else handler.postDelayed(this, 250);
            }
        };
        worker.addListener(ignored -> handler.post(() -> {
            handler.removeCallbacks(report);
            report.run();
        }));
    }

    synchronized String check(Map<String, Object> input) {
        Object value = input.get("number");
        if (!input.keySet().equals(Set.of("number")) || !(value instanceof String)
                || !((String) value).matches("\\+[1-9][0-9]{1,14}")) {
            throw new IllegalArgumentException("Expected one E.164 number");
        }
        String number = (String) value;
        boolean registered = (number.charAt(number.length() - 1) - '0') % 2 == 0;
        String result = Jsons.toJson(Map.of("number", number, "registered", registered,
                "workerId", workerId.get(), "workerGroupId", group));
        try (FileOutputStream output = new FileOutputStream(receipts, true)) {
            output.write((result + "\n").getBytes(StandardCharsets.UTF_8));
        } catch (IOException error) {
            throw new UncheckedIOException(error);
        }
        return result;
    }

    synchronized void prepared(String id) {
        FileOutputStream output = null;
        try {
            output = ready.startWrite();
            output.write(Jsons.toJson(Map.of("workerId", id, "workerGroupId", group,
                    "providerUserId", provider, "checkProfile", profile)).getBytes(StandardCharsets.UTF_8));
            ready.finishWrite(output);
        } catch (IOException error) {
            ready.failWrite(output);
            throw new UncheckedIOException(error);
        }
    }
}
