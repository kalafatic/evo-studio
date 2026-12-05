package eu.kalafatic.dstudio.core.harness;

import java.util.List;
import java.util.Map;

public interface HarnessAdapter {

    String getHarnessId();

    String getHarnessName();

    String getHarnessType();

    List<String> getCapabilities();

    HarnessCapabilityDescriptor getCapabilityDescriptor();

    boolean isAvailable();

    HarnessConnectionTestResult testConnection();

    default void updateConfiguration(Map<String, String> configuration) {
    }

    default Map<String, String> getConnectionConfiguration() {
        return Map.of();
    }

    /**
     * Translates an EVO-Studio provider id to the harness-native runtime id. Harnesses
     * with their own runtime namespace override this; the default keeps the id unchanged.
     */
    default String resolveProviderId(String requestedProviderId) {
        return requestedProviderId == null ? "" : requestedProviderId;
    }

    HarnessExecutionResult execute(HarnessExecutionRequest request, HarnessExecutionSink sink);
}
