/*
 * Versão de Homologação/Testes
 */
package br.gov.serpro.rtc.testesintegracao.validacoes.negocio;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.params.provider.Arguments.arguments;
import static org.springframework.http.MediaType.APPLICATION_JSON;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.io.IOException;
import java.util.stream.Stream;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.core.io.Resource;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;

import tools.jackson.databind.ObjectMapper;

import br.gov.serpro.rtc.api.exceptionhandler.enumeration.ProblemType;
import br.gov.serpro.rtc.api.model.input.OperacaoInput;
import br.gov.serpro.rtc.api.model.input.TributacaoRegularInput;
import br.gov.serpro.rtc.domain.model.enumeration.EstadoItemEnum;
import br.gov.serpro.rtc.domain.service.CalculadoraService;
import br.gov.serpro.rtc.domain.service.exception.ClassificacaoTributariaNaoEncontradaException;
import br.gov.serpro.rtc.domain.service.exception.ClassificacaoTributariaNaoVinculadaSituacaoTributariaException;

/**
 * Cobertura do issue #23: a validação CST × cClassTrib deixou de ser dispensada
 * quando o item não informa NCM/NBS (inclusive NF-e/NFC-e com NCM zerado, cujo
 * NCM é anulado pelo {@code ajustarNcm}). Também cobre o grupo de tributação
 * regular informado em classificação que não exige desoneração, garantindo que
 * sua classificação é resolvida (REG-005) e que o CST é criticado (REG-006)
 * mesmo sem tpDoc, mantendo REG-022 inativo (grupo regular não é rejeitado por
 * existir).
 *
 * A base reaproveitada é {@code entradas/calculadora/ncm-zero/base_operacao.json}
 * (item 000001/000, sem NCM): a classificação 000001 não possui anexo, portanto
 * aceita item sem NCM/NBS.
 */
@SpringBootTest
@AutoConfigureMockMvc
@TestPropertySource(locations = "classpath:application-testes.yml")
@ActiveProfiles("testes")
@DisplayName("CST × cClassTrib sem NCM/NBS e grupo regular (issue #23)")
class Teste_validacao_27_CstCClassTribSemNcmNbs {

    private static final Integer CODIGO_NFE = 55;
    private static final Integer CODIGO_CTE = 57;
    private static final Integer CODIGO_NFCE = 65;

    private static final ProblemType REG_005 = ProblemType.CLASSIFICACAO_TRIBUTARIA_NAO_ENCONTRADA;
    private static final ProblemType REG_006 = ProblemType.CLASSIFICACAO_TRIBUTARIA_NAO_VINCULADA_SITUACAO_TRIBUTARIA;

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ObjectMapper objectMapper;

    @Autowired
    private CalculadoraService calculadoraService;

    @Value("classpath:entradas/calculadora/ncm-zero/base_operacao.json")
    private Resource baseOperacaoResource;

    // ------------------------------------------------------------------
    // Item principal sem NCM/NBS com CST × cClassTrib incompatível → REG-006
    // ------------------------------------------------------------------

    @Test
    @DisplayName("Item sem NCM/NBS: CST incompatível com a classificação gera REG-006")
    void itemSemNcmNbsCstIncompativelReg006() {
        final OperacaoInput op = novaOperacao(null, "200", "000001", null);

        assertThatThrownBy(() -> calculadoraService.calcularTributos(op))
                .isExactlyInstanceOf(ClassificacaoTributariaNaoVinculadaSituacaoTributariaException.class);
    }

    @Test
    @DisplayName("Item sem NCM/NBS: REG-006 observável no endpoint de cálculo (422) e de observabilidade (200)")
    void itemSemNcmNbsReg006ObservavelNosDoisEndpoints() throws Exception {
        final OperacaoInput op = novaOperacao(null, "200", "000001", null);

        postCalculadora(op)
                .andExpect(status().isUnprocessableEntity())
                .andExpect(jsonPath("$.title").value(REG_006.getTitulo()));

        postObservabilidade(op)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.objetos[0].estadoItem").value(EstadoItemEnum.INCONSISTENCIA_ENTRADA.name()))
                .andExpect(jsonPath("$.objetos[0].erros[0].code").value(REG_006.getCodigoErro().codigo()));
    }

    // ------------------------------------------------------------------
    // Grupo regular sem desoneração: par inexistente (REG-005) e par
    // incompatível (REG-006), com e sem tpDoc.
    // ------------------------------------------------------------------

    @ParameterizedTest(name = "tpDoc={0}: tributação regular com par inexistente gera REG-005")
    @MethodSource("tpDocs")
    @DisplayName("Grupo regular (sem desoneração) com cClassTrib inexistente → REG-005")
    void grupoRegularParInexistenteReg005(final Integer tpDoc) {
        final OperacaoInput op = novaOperacao(tpDoc, "000", "000001", null);
        configurarRegular(op, "000", "999999");

        assertThatThrownBy(() -> calculadoraService.calcularTributos(op))
                .isExactlyInstanceOf(ClassificacaoTributariaNaoEncontradaException.class);
    }

    @ParameterizedTest(name = "tpDoc={0}: tributação regular com par incompatível gera REG-006")
    @MethodSource("tpDocs")
    @DisplayName("Grupo regular (sem desoneração) com CST incompatível → REG-006")
    void grupoRegularParIncompativelReg006(final Integer tpDoc) {
        final OperacaoInput op = novaOperacao(tpDoc, "000", "000001", null);
        // 200043 é a classificação regular válida (CST 200); informar CST 000 gera incompatibilidade.
        configurarRegular(op, "000", "200043");

        assertThatThrownBy(() -> calculadoraService.calcularTributos(op))
                .isExactlyInstanceOf(ClassificacaoTributariaNaoVinculadaSituacaoTributariaException.class);
    }

    @Test
    @DisplayName("Grupo regular sem desoneração: REG-006 observável nos dois endpoints")
    void grupoRegularReg006ObservavelNosDoisEndpoints() throws Exception {
        final OperacaoInput op = novaOperacao(null, "000", "000001", null);
        configurarRegular(op, "000", "200043");

        postCalculadora(op)
                .andExpect(status().isUnprocessableEntity())
                .andExpect(jsonPath("$.title").value(REG_006.getTitulo()));

        postObservabilidade(op)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.objetos[0].estadoItem").value(EstadoItemEnum.INCONSISTENCIA_ENTRADA.name()))
                .andExpect(jsonPath("$.objetos[0].erros[0].code").value(REG_006.getCodigoErro().codigo()));
    }

    @Test
    @DisplayName("Grupo regular com cClassTrib inexistente: REG-005 observável na observabilidade")
    void grupoRegularReg005Observavel() throws Exception {
        final OperacaoInput op = novaOperacao(null, "000", "000001", null);
        configurarRegular(op, "000", "999999");

        postObservabilidade(op)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.objetos[0].estadoItem").value(EstadoItemEnum.INCONSISTENCIA_ENTRADA.name()))
                .andExpect(jsonPath("$.objetos[0].erros[0].code").value(REG_005.getCodigoErro().codigo()));
    }

    // ------------------------------------------------------------------
    // Par compatível: item principal sem NCM/NBS e grupo regular compatível
    // continuam aceitos; REG-022 permanece inativo.
    // ------------------------------------------------------------------

    @Test
    @DisplayName("Par compatível do item (000001/000) e do regular: calcula e REG-022 permanece inativo")
    void parCompativelContinuaAceitoReg022Inativo() throws Exception {
        final OperacaoInput op = novaOperacao(null, "000", "000001", null);
        configurarRegular(op, "000", "000001");

        // Sem exceção: o grupo regular não é rejeitado apenas por existir (REG-022 inativo).
        assertThatCode(() -> calculadoraService.calcularTributos(op)).doesNotThrowAnyException();

        postCalculadora(op).andExpect(status().isOk());

        postObservabilidade(op)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.objetos[0].estadoItem").value(EstadoItemEnum.CALCULADO.name()))
                .andExpect(jsonPath("$.objetos[0].tribCalc.IBSCBS.gIBSCBS.vBC").exists());
    }

    // ------------------------------------------------------------------
    // Regressões explícitas dos cenários do report: NF-e e NFC-e com NCM
    // zerado e CT-e sem NCM. NCM "00"/"00000000" em NF-e/NFC-e é anulado pelo
    // ajustarNcm; antes da correção isso dispensava a validação CST × cClassTrib.
    // ------------------------------------------------------------------

    @ParameterizedTest(name = "NF-e, NCM={0}: par válido (000001/000) continua calculando")
    @ValueSource(strings = {"00", "00000000"})
    @DisplayName("NF-e com NCM zerado e par válido continua aceito")
    void nfeNcmZeroParValidoContinuaCalculando(final String ncm) {
        final OperacaoInput op = novaOperacao(CODIGO_NFE, "000", "000001", ncm);

        assertThatCode(() -> calculadoraService.calcularTributos(op)).doesNotThrowAnyException();
    }

    @ParameterizedTest(name = "NFC-e, NCM={0}: par válido (000001/000) continua calculando")
    @ValueSource(strings = {"00", "00000000"})
    @DisplayName("NFC-e com NCM zerado e par válido continua aceito (cobertura adicional)")
    void nfceNcmZeroParValidoContinuaCalculando(final String ncm) {
        final OperacaoInput op = novaOperacao(CODIGO_NFCE, "000", "000001", ncm);

        assertThatCode(() -> calculadoraService.calcularTributos(op)).doesNotThrowAnyException();
    }

    @ParameterizedTest(name = "tpDoc={0}, NCM={1}: NCM zerado anulado não dispensa a validação → REG-006")
    @MethodSource("nfeNfceNcmZeroIncompativel")
    @DisplayName("NF-e/NFC-e com NCM zerado e CST incompatível gera REG-006")
    void nfeNfceNcmZeroCstIncompativelReg006(final Integer tpDoc, final String ncm) {
        final OperacaoInput op = novaOperacao(tpDoc, "200", "000001", ncm);

        assertThatThrownBy(() -> calculadoraService.calcularTributos(op))
                .isExactlyInstanceOf(ClassificacaoTributariaNaoVinculadaSituacaoTributariaException.class);
    }

    @Test
    @DisplayName("CT-e sem NCM e CST incompatível gera REG-006")
    void cteSemNcmCstIncompativelReg006() {
        final OperacaoInput op = novaOperacao(CODIGO_CTE, "200", "000001", null);

        assertThatThrownBy(() -> calculadoraService.calcularTributos(op))
                .isExactlyInstanceOf(ClassificacaoTributariaNaoVinculadaSituacaoTributariaException.class);
    }

    @Test
    @DisplayName("CT-e sem NCM e par válido (000001/000) continua calculando")
    void cteSemNcmParValidoContinuaCalculando() {
        final OperacaoInput op = novaOperacao(CODIGO_CTE, "000", "000001", null);

        assertThatCode(() -> calculadoraService.calcularTributos(op)).doesNotThrowAnyException();
    }

    // ------------------------------------------------------------------
    // Reprodução textual do report: item sem NCM/NBS, cst=000,
    // cClassTrib=200017 (CST 200) e sem tpDoc → REG-006.
    // ------------------------------------------------------------------

    @Test
    @DisplayName("Item sem NCM/NBS, cst=000 e cClassTrib=200017 (report) → REG-006 no serviço")
    void itemSemNcmNbsReportCst000CClassTrib200017Reg006() {
        final OperacaoInput op = novaOperacao(null, "000", "200017", null);

        assertThatThrownBy(() -> calculadoraService.calcularTributos(op))
                .isExactlyInstanceOf(ClassificacaoTributariaNaoVinculadaSituacaoTributariaException.class);
    }

    @Test
    @DisplayName("Item sem NCM/NBS, cst=000 e cClassTrib=200017 (report) → REG-006 observável")
    void itemSemNcmNbsReportReg006Observavel() throws Exception {
        final OperacaoInput op = novaOperacao(null, "000", "200017", null);

        postCalculadora(op)
                .andExpect(status().isUnprocessableEntity())
                .andExpect(jsonPath("$.title").value(REG_006.getTitulo()));

        postObservabilidade(op)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.objetos[0].estadoItem").value(EstadoItemEnum.INCONSISTENCIA_ENTRADA.name()))
                .andExpect(jsonPath("$.objetos[0].erros[0].code").value(REG_006.getCodigoErro().codigo()));
    }

    // ------------------------------------------------------------------
    // Helpers
    // ------------------------------------------------------------------

    private OperacaoInput novaOperacao(final Integer tpDoc, final String cst, final String cClassTrib,
            final String ncm) {
        try {
            final OperacaoInput op = objectMapper.readValue(baseOperacaoResource.getInputStream(), OperacaoInput.class);
            op.setTpDoc(tpDoc);
            op.getItens().get(0).setCst(cst);
            op.getItens().get(0).setCClassTrib(cClassTrib);
            op.getItens().get(0).setNcm(ncm);
            return op;
        } catch (IOException e) {
            throw new java.io.UncheckedIOException(e);
        }
    }

    private void configurarRegular(final OperacaoInput op, final String cst, final String cClassTrib) {
        final TributacaoRegularInput regular = new TributacaoRegularInput();
        regular.setCst(cst);
        regular.setCClassTrib(cClassTrib);
        op.getItens().get(0).setTributacaoRegular(regular);
    }

    private ResultActions postCalculadora(final OperacaoInput op) throws Exception {
        return mockMvc.perform(post("/calculadora/regime-geral")
                .contentType(APPLICATION_JSON)
                .content(objectMapper.writeValueAsString(op)));
    }

    private ResultActions postObservabilidade(final OperacaoInput op) throws Exception {
        return mockMvc.perform(post("/calculadora/observabilidade/regime-geral")
                .contentType(APPLICATION_JSON)
                .content(objectMapper.writeValueAsString(op)));
    }

    static Stream<Arguments> tpDocs() {
        return Stream.of(arguments((Integer) null), arguments(CODIGO_NFE));
    }

    static Stream<Arguments> nfeNfceNcmZeroIncompativel() {
        return Stream.of(
                arguments(CODIGO_NFE, "00"),
                arguments(CODIGO_NFE, "00000000"),
                arguments(CODIGO_NFCE, "00"),
                arguments(CODIGO_NFCE, "00000000"));
    }

}
