package ffdd.opsconsole.content.performanceexport;

import ffdd.opsconsole.shared.config.TestHttpOnlyDeployment.PrimaryOnly;
import lombok.RequiredArgsConstructor;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.stereotype.Component;

@Component
@PrimaryOnly
@RequiredArgsConstructor
class SupportPerformanceExportStartup implements ApplicationRunner {
    private final SupportPerformanceExportService exports;

    @Override
    public void run(ApplicationArguments args) {
        exports.finishLegacyTasks();
    }
}
