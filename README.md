# Mirror da Calculadora RTC

Este repositório acompanha os [releases oficiais da Calculadora RTC de Regime Regular](https://github.com/ReceitaFederal/calculadora-rtc-regime-regular/releases).

O workflow roda às 00:17 e 03:17 UTC, também sob demanda em **Actions → Sincronizar releases da Calculadora RTC** na branch `main`.

## Código e conformidade

Desde a versão oficial `1.7.3`, cada release estável é importado pelo commit exato da tag. A árvore oficial fica sob `source/` para preservar os caminhos da conformidade. O arquivo `upstream-release.json` registra o repositório, a tag e o SHA oficiais. Os snapshots ficam disponíveis como tags Git, por exemplo `1.7.3` e `1.8.0`. O download da imagem Docker deixa de ser necessário.

As tags antigas continuam disponíveis para reproduzir análises históricas. A transição para a conformidade usa o intervalo oficial `1.7.3 → 1.8.0`.

## Banco publicado para o Datasette

A geração usa Java 25, o Maven Wrapper e a configuração Flyway de produção da própria versão oficial. Quando mudam as migrações ou os arquivos de configuração da geração, o workflow cria um SQLite novo, roda `PRAGMA quick_check` e compara seu esquema e dados com o último banco publicado. A comparação ignora o histórico técnico do Flyway e os horários de registro gerados pelas migrações antigas em `VERSAO_BASE_DADO`.

A importação inicial de `1.7.3` estabelece a base do código. Seu banco oficial também se identifica como `v0074`, mas tem diferenças de esquema e dados em relação ao banco histórico do ERP. O workflow preserva o `v0074` já publicado e o usa como referência para avaliar o banco do release seguinte.

Havendo alteração, a versão em `VERSAO_BASE_DADO` define a tag `vNNNN`. Se já existir uma publicação dessa versão que veio de outro release oficial, a tag recebe o sufixo de data UTC do release oficial. O ZIP é publicado apenas no release do banco, com o mesmo contrato do Datasette: um asset `calculadora-pro.db.zip` contendo o arquivo `calculadora-pro.db`.

O estado em `state/database.json` registra o último release oficial avaliado e a última publicação de banco. O estado avança depois da validação ou da publicação. Se a geração falhar, a tag oficial continua disponível e a próxima execução retoma a avaliação do banco sem duplicar uma publicação concluída.
