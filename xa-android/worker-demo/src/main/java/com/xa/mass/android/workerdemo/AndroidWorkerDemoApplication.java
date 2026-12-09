package com.xa.mass.android.workerdemo;

import android.app.Application;

import com.xa.mass.android.capabilityhttp.AndroidCapabilityHttpServer;
import com.xa.mass.android.capabilities.AndroidDemoCapabilities;
import com.xa.mass.worker.android.AndroidWorker;
import com.xa.mass.worker.execution.WorkerEventDefinition;
import com.xa.mass.worker.android.AndroidWorkerProperties;
import com.xa.mass.worker.runtime.WorkerLifecycle;

import java.io.IOException;
import java.net.URI;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.LinkedHashMap;

public class AndroidWorkerDemoApplication extends Application {

    static final String WORKER_GROUP_ID = "android-demo-workers";

    private AndroidWorker worker;
    private AndroidWorkerHostControl workerControl;
    private AndroidDemoCapabilities demoCapabilities;
    private AndroidWorkerLabEvents labEvents;
    private AndroidMessageDemo messages;
    private AndroidMessageNotifications messageNotifications;
    private AndroidCapabilityHttpServer capabilityHttpServer;
    private String capabilityHttpDiagnostic;
    private String connectionStartupError;

    @Override
    public void onCreate() {
        super.onCreate();
        AndroidDeviceProperties deviceProperties =
                new AndroidDeviceProperties(this);
        demoCapabilities = new AndroidDemoCapabilities(this);
        labEvents = new AndroidWorkerLabEvents();
        List<WorkerEventDefinition<?>> workerDefinitions = new ArrayList<>();
        workerDefinitions.addAll(demoCapabilities.definitions());
        workerDefinitions.addAll(labEvents.definitions());
        // Sending is a Worker capability only. HTTP retains the existing definitions and read-only message evidence.
        List<WorkerEventDefinition<?>> hostDefinitions = new ArrayList<>(workerDefinitions);
        messages = new AndroidMessageDemo(() -> worker == null ? null : worker.snapshot(), deviceProperties.demoPhone());
        workerDefinitions.add(messages.sendingDefinition());
        hostDefinitions.add(messages.observationDefinition());
        // Pure presentation owners also exist when required access material cannot be loaded.
        // A previous process's notification can never recover its Reporter.
        messageNotifications = new AndroidMessageNotifications(this, messages);
        messages.addListener(messageNotifications::requestRefresh);
        URI runtimeApiBaseUrl;
        AndroidWorkerAccessFile access;
        try {
            runtimeApiBaseUrl = URI.create(getString(R.string.runtime_api_base_url));
            access = loadWorkerAccess(runtimeApiBaseUrl);
        } catch (RuntimeException error) {
            connectionStartupError = "Worker 接入不可用，请检查构建地址和私有 worker-access.json，然后完整重启 App。";
            capabilityHttpDiagnostic = "Worker access is unavailable";
            return;
        }
        try {
            AndroidWorkerProperties properties = deviceProperties;
            String registrationKey = null;
            AndroidRegistrationCheck registration = null;
            if (access.providerUserId != null) {
                registration = new AndroidRegistrationCheck(getNoBackupFilesDir(), getPackageName(), access.workerGroupId,
                        access.providerUserId, () -> worker.snapshot().workerId());
                String profile = registration.profile;
                properties = context -> {
                    var snapshot = new LinkedHashMap<>(deviceProperties.getProperties(context));
                    snapshot.put("checkProfile", profile);
                    return snapshot;
                };
                workerDefinitions.add(registration.definition());
                registrationKey = getPackageName();
            }
            worker = AndroidWorker.create(
                    this,
                    runtimeApiBaseUrl,
                    access.workerGroupId,
                    registrationKey,
                    properties,
                    Collections.unmodifiableList(workerDefinitions),
                    access.options
            );
            if (registration != null) {
                registration.observeConnection(worker);
            }
        } catch (RuntimeException unavailable) {
            // The concrete client can reject a URI that passed the shared credential checks.
            // Worker.create owns cleanup of partially constructed SDK resources.
            connectionStartupError = "无法初始化 Worker 连接，请检查构建地址并完整重启 App。";
            capabilityHttpDiagnostic = "Connection initialization is unavailable";
            return;
        }
        worker.addListener(snapshot -> {
            if (snapshot.state() == WorkerLifecycle.State.STOPPED
                    && worker.snapshot().state() == WorkerLifecycle.State.STOPPED) messages.revokeReporters();
        });
        workerControl = AndroidWorkerHostControl.create(worker);
        capabilityHttpServer = AndroidCapabilityHttpServer.create(
                getResources().getInteger(R.integer.capability_http_port),
                AndroidWorkerHostEvents.assemble(
                        hostDefinitions,
                        workerControl,
                        demoCapabilities,
                        labEvents
                )
        );
        try {
            capabilityHttpServer.start();
        } catch (IOException error) {
            capabilityHttpDiagnostic = diagnosticMessage(error);
            capabilityHttpServer.close();
        }
        workerControl.start();
    }

    AndroidWorkerAccessFile loadWorkerAccess(URI runtimeApiBaseUrl) {
        return AndroidWorkerAccessFile.load(this, runtimeApiBaseUrl,
                getResources().getBoolean(R.bool.gateway_credential_required));
    }

    String connectionStartupError() { return connectionStartupError; }
    boolean hasWorker() { return worker != null; }

    AndroidWorkerHostControl workerControl() {
        if (workerControl == null) {
            throw new IllegalStateException(
                    "Android Worker is not initialized"
            );
        }
        return workerControl;
    }

    AndroidDemoCapabilities demoCapabilities() {
        if (demoCapabilities == null) {
            throw new IllegalStateException(
                    "Android demo capabilities are not initialized"
            );
        }
        return demoCapabilities;
    }

    AndroidMessageDemo messages() { return messages; }
    AndroidMessageNotifications messageNotifications() { return messageNotifications; }

    boolean capabilityHttpRunning() {
        return capabilityHttpServer != null
                && capabilityHttpServer.isRunning();
    }

    URI capabilityHttpEndpoint() {
        return capabilityHttpServer == null
                ? null
                : capabilityHttpServer.endpoint();
    }

    String capabilityHttpDiagnostic() {
        return capabilityHttpDiagnostic;
    }

    @Override
    public void onTerminate() {
        if (capabilityHttpServer != null) {
            capabilityHttpServer.close();
        }
        if (workerControl != null) {
            workerControl.close();
        }
        super.onTerminate();
    }

    private static String diagnosticMessage(IOException error) {
        String message = error.getMessage();
        return message == null || message.trim().isEmpty()
                ? error.getClass().getSimpleName()
                : message;
    }
}
