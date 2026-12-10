package com.aida.channel.service;

import com.aida.config.AidaProperties;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.assertj.core.api.Assertions.assertThat;

class OpenClawBridgeServiceTest {

    @TempDir
    Path temp;

    @Test
    void configuresAcpxAgentsAndBacksUpExistingConfig() throws Exception {
        Path install = Files.createDirectories(temp.resolve("install"));
        Path script = install.resolve("aida-acp.cmd");
        Files.writeString(script, "@echo off\r\n", java.nio.charset.StandardCharsets.US_ASCII);

        Path state = Files.createDirectories(temp.resolve("state"));
        Path config = state.resolve("openclaw.json");
        ObjectMapper mapper = new ObjectMapper();
        JsonNode existing = mapper.readTree("""
                {"plugins":{"entries":{"acpx":{"config":{"agents":{
                  "aida-agent":{"command":"old/python.exe","args":["--peer","old-wxid"]}
                }}}}},"other":{"keep":true}}
                """);
        Files.writeString(config, mapper.writeValueAsString(existing));

        AidaProperties props = new AidaProperties();
        props.getChannel().setInstallDir(install.toString());
        props.getAgent().setInternalToken("unit-test-internal-token");
        OpenClawBridgeService service = new OpenClawBridgeService(props, mapper);

        OpenClawBridgeService.ConfigureResult result = service.configure(
                new OpenClawBridgeService.ConfigureRequest(state.toString(), "new-wxid", "new-qq"));

        assertThat(result.backupPath()).isNotBlank();
        assertThat(Path.of(result.backupPath())).exists();
        JsonNode root = mapper.readTree(config.toFile());
        assertThat(root.path("other").path("keep").asBoolean()).isTrue();
        JsonNode wechat = root.path("plugins").path("entries").path("acpx")
                .path("config").path("agents").path("aida-agent");
        assertThat(wechat.path("command").asText()).contains("aida-acp.cmd");
        assertThat(wechat.path("args").size()).isEqualTo(4);
        assertThat(wechat.path("args").get(3).asText()).isEqualTo("new-wxid");

        OpenClawBridgeService.OpenClawStatus status = service.status(state.toString());
        assertThat(status.configured()).isTrue();
        assertThat(status.wechatPeer()).isEqualTo("new-wxid");
        assertThat(status.qqPeer()).isEqualTo("new-qq");
        assertThat(state.resolve("aida-internal.token")).exists();
    }
}
