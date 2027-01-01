package br.gov.serpro.rtc.testesintegracao.observabilidade;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.nio.charset.StandardCharsets;
import java.time.OffsetDateTime;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.core.io.Resource;
import org.springframework.http.MediaType;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.util.StreamUtils;
import tools.jackson.databind.ObjectMapper;

import br.gov.serpro.rtc.api.model.input.OperacaoInput;

@SpringBootTest
@AutoConfigureMockMvc
@TestPropertySource(locations = "classpath:application-testes.yml")
@ActiveProfiles("testes")
class ObservabilidadeControllerTest {

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ObjectMapper objectMapper;

    @Value("classpath:entradas/calculoscorretos/observabilidade/entrada.json")
    private Resource entradaJson;

    @Test
    void deveProcessarOperacaoComObservabilidadeViaEndpoint() throws Exception {
        final String json = StreamUtils.copyToString(entradaJson.getInputStream(), StandardCharsets.UTF_8);

        mockMvc.perform(post("/calculadora/observabilidade/regime-geral")
                .contentType(MediaType.APPLICATION_JSON)
                .content(json))
            .andExpect(status().isOk())

            .andExpect(jsonPath("$.objetos[0].nObj").value(1))
            .andExpect(jsonPath("$.objetos[0].estadoItem").value("INCONSISTENCIA_ENTRADA"))

            .andExpect(jsonPath("$.objetos[1].nObj").value(2))
            .andExpect(jsonPath("$.objetos[1].estadoItem").value("NAO_IMPLEMENTADO"))

            .andExpect(jsonPath("$.objetos[2].nObj").value(3))
            .andExpect(jsonPath("$.objetos[2].estadoItem").value("INCONSISTENCIA_ENTRADA"))

            .andExpect(jsonPath("$.objetos[3].nObj").value(4))
            .andExpect(jsonPath("$.objetos[3].estadoItem").value("INCONSISTENCIA_ENTRADA"))

            .andExpect(jsonPath("$.objetos[4].nObj").value(5))
            .andExpect(jsonPath("$.objetos[4].estadoItem").value("CALCULADO"))

            // Item 6 informa aliquotasNominais (obrigatorias a partir de 2027 para
            // CST que exige o grupo IBS/CBS): o calculo passa a ser uma simulacao.
            .andExpect(jsonPath("$.objetos[5].nObj").value(6))
            .andExpect(jsonPath("$.objetos[5].estadoItem").value("CALCULO_SIMULADO"));
    }

    @ParameterizedTest
    @CsvSource({
            "2026-12-31T23:59:59-03:00,000,absent",
            "2027-01-01T03:00:00-03:00,000,absent",
            "2027-01-01T03:00:00-03:00,010,absent",
            "2028-01-01T03:00:00-03:00,000,6"
    })
    void deveAplicarAvisoTemporalRealNoEndpoint(String data, String cst, String esperado) throws Exception {
        String fixture = StreamUtils.copyToString(entradaJson.getInputStream(), StandardCharsets.UTF_8);
        OperacaoInput operacao = objectMapper.readValue(fixture, OperacaoInput.class);
        operacao.setDhFatoGerador(OffsetDateTime.parse(data));
        operacao.getItens().get(0).setCst(cst);
        String json = objectMapper.writeValueAsString(operacao);
        var result = mockMvc.perform(post("/calculadora/observabilidade/regime-geral")
                .contentType(MediaType.APPLICATION_JSON)
                .content(json));
        if ("absent".equals(esperado)) {
            result.andExpect(status().isOk()).andExpect(header().doesNotExist("x-warning-dados-simulados"));
        } else {
            result.andExpect(status().isOk()).andExpect(header().string("x-warning-dados-simulados", esperado));
        }
    }
}
