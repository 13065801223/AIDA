package com.aida.arch;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.tngtech.archunit.base.DescribedPredicate;
import com.tngtech.archunit.core.domain.JavaMethodCall;
import com.tngtech.archunit.core.importer.ImportOption;
import com.tngtech.archunit.junit.AnalyzeClasses;
import com.tngtech.archunit.junit.ArchTest;
import com.tngtech.archunit.lang.ArchRule;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.stream.Stream;

import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.noClasses;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * 软删除公约的自动化守卫（ADR-0002「执行约束」）。
 *
 * <p>两条规则：
 * <ol>
 *   <li>禁止调用 MyBatis-Plus 的物理删除方法（removeById / deleteById 等）；</li>
 *   <li>禁止源码里出现 {@code DELETE FROM}，唯一白名单是 {@link com.aida.run.RunEventCleanupJob}。</li>
 * </ol>
 */
@AnalyzeClasses(packages = "com.aida", importOptions = ImportOption.DoNotIncludeTests.class)
class SoftDeleteConventionTest {

    /** MyBatis-Plus BaseMapper 上的物理删除入口。 */
    private static final Set<String> FORBIDDEN_MAPPER_METHODS = Set.of(
            "deleteById", "deleteByMap", "delete", "deleteByIds", "deleteBatchIds",
            "removeById", "removeByMap", "remove", "removeByIds");

    /** 物理删除白名单（ADR-0002）：run_event 30 天保留期清理。 */
    private static final String DELETE_WHITELIST_CLASS = "RunEventCleanupJob.java";

    @ArchTest
    static final ArchRule no_physical_delete_call_on_mapper = noClasses()
            .should().callMethodWhere(DescribedPredicate.describe(
                    "MyBatis-Plus 的物理删除方法",
                    (JavaMethodCall call) ->
                            call.getTarget().getOwner().isAssignableTo(BaseMapper.class)
                                    && FORBIDDEN_MAPPER_METHODS.contains(call.getTarget().getName())))
            .because("业务表只允许软删，统一走 SoftDeleteService.markDeleted(...)（ADR-0002）");

    @Test
    @DisplayName("源码里不得出现 DELETE FROM（白名单：RunEventCleanupJob）")
    void noPhysicalDeleteSqlInSources() throws IOException {
        Path sourceRoot = Paths.get("src", "main", "java");
        assertThat(sourceRoot).as("源码目录（相对 backend 模块根）").exists();

        List<String> offenders;
        try (Stream<Path> files = Files.walk(sourceRoot)) {
            offenders = files
                    .filter(path -> path.toString().endsWith(".java"))
                    .filter(path -> !DELETE_WHITELIST_CLASS.equals(path.getFileName().toString()))
                    .filter(this::containsDeleteFrom)
                    .map(Path::toString)
                    .toList();
        }

        assertThat(offenders)
                .as("物理删除只允许出现在 RunEventCleanupJob（ADR-0002 白名单）")
                .isEmpty();
    }

    @Test
    @DisplayName("软删除入口存在且唯一：SoftDeleteService")
    void softDeleteServiceExists() {
        assertThat(com.aida.common.softdelete.SoftDeleteService.class).isNotNull();
        assertThat(com.aida.common.softdelete.SoftDeleteTable.values())
                .as("软删表白名单数量（M1：6；M2 +3；M3 新增 file_object / kb_document / kb_chunk / agent_memory）")
                .hasSize(13);
    }

    private boolean containsDeleteFrom(Path path) {
        try {
            String content = Files.readString(path, StandardCharsets.UTF_8).toUpperCase(Locale.ROOT);
            return content.contains("DELETE FROM");
        } catch (IOException ex) {
            throw new UncheckedIOException(ex);
        }
    }
}
