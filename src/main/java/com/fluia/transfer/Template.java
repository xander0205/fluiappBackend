package com.fluia.transfer;

import static com.fluia.transfer.Template.Kind.*;

import java.time.LocalDate;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Plantillas para cargar datos. Cada una es una hoja con los mismos campos de su formulario.
 * El orden importa: primero lo que otras hojas mencionan por nombre.
 */
enum Template {
    CATEGORIES("categorias", "Categorías", "Tus categorías actuales. Agrega filas para crear más y úsalas en las otras hojas",
            must("Nombre de la categoría", TEXT, "Por ejemplo, Restaurantes", 60), choice("Tipo", true, "Para qué sirve", ordered("Gasto", "EXPENSE", "Ingreso", "INCOME")),
            list("Dentro de", "Categoría principal. Vacío: es una principal", Source.PARENTS)),
    ACCOUNTS("cuentas", "Cuentas", "Dinero en bancos, billeteras y efectivo",
            must("Nombre de la cuenta", TEXT, "Como quieres verla en FLUIA", 80), choice("Tipo", true, "Tipo de cuenta", accountTypes()),
            list("Entidad", "Banco o billetera. Puedes escribir otra", Source.INSTITUTIONS), must("Saldo", SIGNED, "Lo que hay en la cuenta en la fecha del saldo", 0),
            opt("Fecha del saldo", PAST, "Vacío: hoy"), yes("Cobra 4x1000", "Sí, si el banco te cobra ese impuesto"), yes("Privada", "Sí, para que los demás del hogar no la vean")),
    CARDS("tarjetas", "Tarjetas", "Tarjetas de crédito, cupo y último extracto",
            must("Nombre de la tarjeta", TEXT, "Como quieres verla en FLUIA", 80), list("Entidad", "Banco que la emite. Puedes escribir otra", Source.INSTITUTIONS),
            must("Deuda actual", MONEY, "Lo que debes hoy. Si no debes, 0", 0), must("Cupo total", MONEY, "Cupo aprobado", 0), opt("Día de corte", DAY, "De 1 a 31"), opt("Día de pago", DAY, "Día límite de pago, de 1 a 31"),
            opt("Tasa efectiva anual (%)", RATE, "Escribe 25,5 para 25,5 %"), opt("Cuota de manejo", MONEY, "Valor mensual"), opt("Pago mensual previsto", MONEY, "Lo que piensas pagar cada mes"),
            opt("Fecha de la deuda", PAST, "Vacío: hoy"), opt("Corte del extracto", DATE, "Fecha de corte del último extracto"), opt("Inicio del período", DATE, "Primer día facturado"),
            opt("Fecha límite del extracto", DATE, "Hasta cuándo puedes pagarlo"), opt("Pago total del extracto", MONEY, "Valor total por pagar"), opt("Pago mínimo del extracto", MONEY, "Valor mínimo"), yes("Privada", "Sí, para que los demás del hogar no la vean")),
    LOANS("creditos", "Créditos", "Lo que debes y su cuota. La cuota llega sola al presupuesto y al flujo de caja",
            must("Nombre del crédito", TEXT, "Como quieres verlo en FLUIA", 80), list("Entidad", "Quien te prestó. Puedes escribir otra", Source.INSTITUTIONS), needed("Tipo de crédito", "Uno de tu lista en Ajustes", Source.LOAN_TYPES),
            must("Cuánto debes", MONEY, "En el extracto: saldo capital", 0), must("Cuota mensual", MONEY, "Lo que pagas cada mes, con seguros", 0), must("Día de pago", DAY, "De 1 a 31", 0),
            must("Tasa (%)", RATE, "Escribe 12,48 para 12,48 %. Si no te cobran intereses, 0", 0), choice("Modalidad de la tasa", true, "Como aparece en el extracto", rateTypes()),
            list("Pagas desde", "Nombre de una cuenta. Puede venir en la hoja Cuentas", Source.MONEY), opt("Fecha de ese saldo", PAST, "Vacío: hoy"), opt("Seguros por mes", MONEY, "Ya incluidos en la cuota"),
            opt("Cuotas que faltan", COUNT, "Vacío: se calculan"), opt("Monto desembolsado", MONEY, "Lo que te prestaron"), opt("Fecha de desembolso", PAST, "Cuándo te lo entregaron"), opt("Cuotas pactadas", COUNT, "Total de cuotas del contrato"),
            opt("Últimos 4 dígitos", DIGITS, "Solo los últimos 4 del número del crédito"), choice("La tasa es", false, "Vacío: no lo sé", ordered("Fija", "FIXED", "Variable o en UVR", "VARIABLE")),
            choice("El banco cobra intereses por", false, "Vacío: meses iguales", ordered("Meses iguales", "MONTH", "Días reales, año de 360", "DAYS_360", "Días reales, año de 365", "DAYS_365")), yes("Privado", "Sí, para que los demás del hogar no lo vean")),
    ASSETS("patrimonio", "Patrimonio", "Bienes e inversiones, para calcular lo que tienes menos lo que debes",
            must("Nombre del bien", TEXT, "Por ejemplo, Apartamento", 80), choice("Tipo", true, "Clase de bien", ordered("Inmueble", "PROPERTY", "Vehículo", "VEHICLE", "Inversión", "INVESTMENT", "Otro", "OTHER")),
            must("Valor", MONEY, "Lo que vale hoy", 0), opt("Fecha del valor", PAST, "Vacío: hoy"), yes("Privado", "Sí, para que los demás del hogar no lo vean")),
    RECURRING("recurrentes", "Recurrentes", "Ingresos, gastos y pagos que se repiten. Alimentan el flujo de caja",
            must("Nombre del recurrente", TEXT, "Por ejemplo, Arriendo", 120), choice("Tipo", true, "Un crédito nuevo ya trae su cuota: no la repitas aquí", ordered("Ingreso", "INCOME", "Gasto", "EXPENSE", "Pago de deuda", "OBLIGATION")),
            must("Valor", MONEY, "Valor de cada vez", 0), choice("Frecuencia", true, "Cada cuánto se repite", frequencies()), must("Primera fecha", DATE, "Primer pago o cobro que quieres incluir. En una factura, su fecha límite de pago", 0), opt("Fecha final", DATE, "Vacío: sin final"),
            list("Categoría", "Para ingresos y gastos. Una subcategoría va así: Principal › Subcategoría", Source.CATEGORIES), list("Cuenta", "Cuenta o tarjeta con que se paga, o que recibe el ingreso", Source.PAYERS), list("Deuda que paga", "Solo para Pago de deuda", Source.DEBTS),
            opt("Avisar días antes", NOTICE, "De 0 a 60. Vacío: 3"), yes("Valor por confirmar", "Sí, si aún no sabes el valor exacto"), yes("Privado", "Sí, para que los demás del hogar no lo vean"),
            opt("Factura desde", DATE, "Solo para gastos: inicio del período facturado"), opt("Factura hasta", DATE, "Fin de ese período. Los siguientes se calculan solos")),
    BUDGET("presupuesto", "Presupuesto", "Tope de gasto por categoría, para todo un año",
            needed("Categoría presupuestada", "Categoría o subcategoría de gasto. Deja sin valores las que no uses", Source.EXPENSES), must("Año", YEAR, "Por ejemplo, 2027", 0), opt("Todos los meses", MONEY, "Un solo valor para los doce meses"),
            opt("Enero", MONEY, "Reemplaza el valor general en ese mes"), month("Febrero"), month("Marzo"), month("Abril"), month("Mayo"), month("Junio"), month("Julio"), month("Agosto"), month("Septiembre"), month("Octubre"), month("Noviembre"), month("Diciembre"), opt("Nota", TEXT, "Solo para ti; no se guarda", 200)),
    MOVEMENTS("movimientos", "Movimientos", "Lo que ya entró, salió o se pagó",
            must("Fecha del movimiento", PAST, "No puede ser futura ni anterior al saldo de la cuenta", 0),
            choice("Tipo", true, "Qué pasó con el dinero", ordered("Gasto", "EXPENSE", "Ingreso", "INCOME", "Transferencia", "TRANSFER", "Pago de deuda", "DEBT_PAYMENT", "Abono extra a crédito", "EXTRA")),
            must("Descripción", TEXT, "En qué fue", 200), must("Valor", MONEY, "Siempre positivo", 0), list("Categoría", "Obligatoria en gastos e ingresos. Una subcategoría va así: Principal › Subcategoría", Source.CATEGORIES),
            list("Sale de", "Cuenta o tarjeta. Vacío en ingresos", Source.PAYERS), list("Entra a", "Cuenta que recibe, o deuda que pagas. Vacío en gastos", Source.ALL), opt("Cuotas", INSTALLMENTS, "Solo compras con tarjeta"),
            opt("Intereses", MONEY, "Solo pagos de crédito. Total, con mora"), opt("De ellos, mora", MONEY, "Parte de los intereses que fue mora"), opt("Seguros", MONEY, "Solo pagos de crédito"), opt("Otros cargos", MONEY, "Solo pagos de crédito"), opt("Notas", TEXT, "Lo que quieras recordar", 1000));

    enum Kind { TEXT, MONEY, SIGNED, DAY, COUNT, INSTALLMENTS, NOTICE, YEAR, RATE, DATE, PAST, DIGITS, CHOICE, YES, LIST }
    /** Valores del hogar que se ofrecen como lista en Excel. */
    enum Source { PARENTS, INSTITUTIONS, LOAN_TYPES, CATEGORIES, EXPENSES, MONEY, PAYERS, DEBTS, ALL }

    /** max: longitud del texto; 0 si no aplica. */
    record Column(String name, Kind kind, boolean required, String help, int max, Map<String, String> choices, Source source) {
        String key() { return BudgetLayout.compact(name); }
        String header() { return required ? name + " *" : name; }
    }

    static final String SAMPLE = "(ejemplo)";

    final String slug, sheet, purpose;
    final List<Column> columns;

    Template(String slug, String sheet, String purpose, Column... columns) { this.slug = slug; this.sheet = sheet; this.purpose = purpose; this.columns = List.of(columns); }

    /** La primera columna es distinta en cada plantilla y la identifica, aunque cambie el nombre de la hoja o sea un CSV. */
    static Template of(List<SheetReader.Value> header) {
        return header.isEmpty() || header.getFirst().blank() ? null : Arrays.stream(values()).filter(t -> t.columns.getFirst().key().equals(BudgetLayout.compact(header.getFirst().text()))).findFirst().orElse(null);
    }

    /** Filas ficticias, identificadas en su nombre. Las categorías se piden por su código del sistema con «@». */
    List<List<Object>> samples(LocalDate today) {
        LocalDate month = today.withDayOfMonth(1), next = month.plusMonths(1), before = today.minusDays(10);
        String bank = "Ahorros " + SAMPLE, card = "Tarjeta azul " + SAMPLE;
        return switch (this) {
            case CATEGORIES -> List.of(row("Restaurantes " + SAMPLE, "Gasto", "@FOOD"));
            case ACCOUNTS -> List.of(row(bank, "Cuenta de ahorro", "Bancolombia", 3_500_000, before, "No", "No"), row("Efectivo " + SAMPLE, "Efectivo", null, 200_000, before, "No", "No"));
            case CARDS -> List.of(row(card, "Bancolombia", 850_000, 5_000_000, 15, 5, 25.5, 0, null, before));
            case LOANS -> List.of(row("Crédito de vivienda " + SAMPLE, "Bancolombia", "Hipotecario", 120_000_000, 1_450_000, 10, 11.5, "Efectiva anual (EA)", null, null, 90_000),
                    row("Préstamo de un familiar " + SAMPLE, null, "Otro", 2_000_000, 200_000, 20, 0, "Mensual (MV)"));
            case ASSETS -> List.of(row("Apartamento " + SAMPLE, "Inmueble", 210_000_000, before, "No"), row("Moto " + SAMPLE, "Vehículo", 7_500_000, before, "No"));
            case RECURRING -> List.of(row("Salario " + SAMPLE, "Ingreso", 4_800_000, "Cada mes", next.withDayOfMonth(28), null, "@SALARY"), row("Administración " + SAMPLE, "Gasto", 320_000, "Cada mes", next.withDayOfMonth(5), null, "@HOUSING"),
                    row("Seguro del vehículo " + SAMPLE, "Gasto", 900_000, "Cada año", next.withDayOfMonth(15), null, "@TRANSPORT", null, null, 10, "Sí"));
            case BUDGET -> List.of(row("@FOOD", today.getYear() + 1, 900_000, null, null, null, null, null, null, null, null, null, null, null, 1_200_000, SAMPLE), row("@TRANSPORT", today.getYear() + 1, 350_000, null, null, null, null, null, null, null, null, null, null, null, null, SAMPLE));
            case MOVEMENTS -> List.of(row(today.minusDays(4), "Ingreso", "Venta " + SAMPLE, 250_000, "@OTHER_INCOME", null, bank), row(today.minusDays(3), "Gasto", "Mercado " + SAMPLE, 180_000, "@FOOD", bank),
                    row(today.minusDays(2), "Transferencia", "Retiro " + SAMPLE, 100_000, null, bank, "Efectivo " + SAMPLE));
        };
    }

    /** Hojas que mencionan categorías: se descargan junto a la lista de categorías. */
    boolean usesCategories() { return this == RECURRING || this == BUDGET || this == MOVEMENTS; }

    private static List<Object> row(Object... v) { return Arrays.asList(v); }

    private static Column must(String name, Kind kind, String help, int max) { return new Column(name, kind, true, help, max, null, null); }
    private static Column opt(String name, Kind kind, String help) { return opt(name, kind, help, 0); }
    private static Column opt(String name, Kind kind, String help, int max) { return new Column(name, kind, false, help, max, null, null); }
    private static Column month(String name) { return opt(name, MONEY, "Igual que enero"); }
    private static Column yes(String name, String help) { return new Column(name, YES, false, help, 0, ordered("Sí", "true", "No", "false"), null); }
    private static Column choice(String name, boolean required, String help, Map<String, String> choices) { return new Column(name, CHOICE, required, help, 0, choices, null); }
    private static Column list(String name, String help, Source source) { return new Column(name, LIST, false, help, length(source), null, source); }
    private static Column needed(String name, String help, Source source) { return new Column(name, LIST, true, help, length(source), null, source); }
    private static int length(Source s) { return s == Source.CATEGORIES || s == Source.EXPENSES ? 130 : 80; }

    private static Map<String, String> ordered(String... pairs) {
        Map<String, String> map = new LinkedHashMap<>();
        for (int i = 0; i < pairs.length; i += 2) map.put(pairs[i], pairs[i + 1]);
        return map;
    }
    private static Map<String, String> accountTypes() { return ordered("Cuenta bancaria", "BANK", "Cuenta de ahorro", "SAVINGS", "Efectivo", "CASH", "Billetera digital", "WALLET"); }
    private static Map<String, String> rateTypes() { return ordered("Efectiva anual (EA)", "EA", "Nominal mes vencido (NMV)", "NMV", "Mensual (MV)", "MV"); }
    private static Map<String, String> frequencies() {
        return ordered("Cada mes", "MONTHLY", "Cada quincena", "SEMIMONTHLY", "Cada dos semanas", "BIWEEKLY", "Cada semana", "WEEKLY", "Cada dos meses", "BIMONTHLY", "Cada trimestre", "QUARTERLY", "Cada semestre", "SEMIANNUAL", "Cada año", "YEARLY");
    }
}
