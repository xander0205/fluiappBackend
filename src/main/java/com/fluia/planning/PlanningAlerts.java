package com.fluia.planning;

import com.fluia.shared.Member;
import java.time.YearMonth;
import java.util.ArrayList;
import java.util.List;
import org.springframework.stereotype.Component;

/** Avisos que nacen de presupuestos y metas. */
@Component
public class PlanningAlerts {
    public record Alert(String kind, String severity, String title, String body, String key) {}

    private final BudgetService budgets;
    private final PocketService pockets;

    PlanningAlerts(BudgetService budgets, PocketService pockets) { this.budgets = budgets; this.pockets = pockets; }

    public List<Alert> alerts(Member m) {
        List<Alert> result = new ArrayList<>();
        YearMonth month = YearMonth.from(m.today());
        for (var b : budgets.month(m, month).rows()) {
            String who = b.userName() == null ? "" : " de " + b.userName();
            if (b.status().equals("EXCEEDED")) result.add(new Alert("BUDGET", "DANGER", "Superaste el presupuesto de " + b.category() + who, "Revisa los gastos de este mes.", "budget:" + b.id() + ":over"));
            if (b.status().equals("WARNING")) result.add(new Alert("BUDGET", "WARNING", "Vas en el " + b.percent().setScale(0, java.math.RoundingMode.DOWN) + " % del presupuesto de " + b.category() + who, "Aún estás a tiempo de ajustar.", "budget:" + b.id() + ":warn"));
        }
        for (var p : pockets.list(m)) {
            if ("REACHED".equals(p.status())) result.add(new Alert("GOAL", "INFO", "Completaste «" + p.name() + "»", "Alcanzaste el valor objetivo.", "goal:" + p.id() + ":" + p.targetAmount()));
            if ("OVERDUE".equals(p.status())) result.add(new Alert("GOAL", "WARNING", "La fecha de «" + p.name() + "» ya pasó", "Ajusta la fecha o el aporte.", "goal:" + p.id() + ":" + p.targetDate()));
        }
        return result;
    }
}
