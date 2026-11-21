package com.ouro.service;

import com.ouro.entity.Appointment;
import com.ouro.entity.Therapist;
import com.ouro.entity.User;
import com.ouro.repository.AppointmentRepository;
import com.ouro.repository.TherapistRepository;
import com.ouro.repository.UserRepository;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.DayOfWeek;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.format.TextStyle;
import java.time.temporal.TemporalAdjusters;
import java.util.*;

/**
 * Estadísticas de sesiones y facturación para el panel de admin.
 * Sesión = turno RESERVED o COMPLETED cuya fecha cae en el período (los CANCELLED se cuentan aparte).
 * Dinero = precio cobrado del turno, separado por moneda (sin conversión).
 * Las fechas de turnos se guardan en hora ART.
 */
@Service
public class AdminStatsService {

    private static final ZoneId ART = ZoneId.of("America/Argentina/Buenos_Aires");
    private static final Locale ES = new Locale("es", "AR");

    public enum Period { WEEK, MONTH, YEAR }

    private final AppointmentRepository appointmentRepository;
    private final TherapistRepository therapistRepository;
    private final UserRepository userRepository;

    public AdminStatsService(AppointmentRepository appointmentRepository,
                             TherapistRepository therapistRepository,
                             UserRepository userRepository) {
        this.appointmentRepository = appointmentRepository;
        this.therapistRepository = therapistRepository;
        this.userRepository = userRepository;
    }

    @Transactional(readOnly = true)
    public Map<String, Object> getStats(Integer adminUserId, String periodParam, LocalDate date, Integer therapistId) {
        User admin = userRepository.findById(adminUserId)
                .orElseThrow(() -> new RuntimeException("Usuario no encontrado"));
        if (admin.getRole() != User.Role.ADMIN) {
            throw new SecurityException("Acceso denegado: se requiere rol ADMIN");
        }

        Period period;
        try {
            period = Period.valueOf(periodParam.toUpperCase());
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException("Período inválido: " + periodParam);
        }
        LocalDate ref = date != null ? date : LocalDate.now(ART);

        LocalDate fromDate = switch (period) {
            case WEEK -> ref.with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY));
            case MONTH -> ref.withDayOfMonth(1);
            case YEAR -> ref.withDayOfYear(1);
        };
        LocalDate toDate = switch (period) {
            case WEEK -> fromDate.plusWeeks(1);
            case MONTH -> fromDate.plusMonths(1);
            case YEAR -> fromDate.plusYears(1);
        };
        LocalDateTime from = fromDate.atStartOfDay();
        LocalDateTime to = toDate.atStartOfDay();
        LocalDateTime now = LocalDateTime.now(ART);

        List<Appointment> appointments = appointmentRepository.findForStats(from, to);

        // Filas por terapeuta: incluye a todas las aprobadas aunque no tengan sesiones,
        // más cualquier otra con turnos en el período.
        Map<Integer, Totals> byTherapist = new LinkedHashMap<>();
        Map<Integer, Therapist> therapists = new HashMap<>();
        for (Therapist t : therapistRepository.findByApprovalStatus(Therapist.ApprovalStatus.APPROVED)) {
            therapists.put(t.getId(), t);
            byTherapist.put(t.getId(), new Totals());
        }

        Totals global = new Totals();
        for (Appointment a : appointments) {
            Therapist t = a.getTherapist();
            therapists.putIfAbsent(t.getId(), t);
            byTherapist.computeIfAbsent(t.getId(), k -> new Totals()).add(a, now);
            global.add(a, now);
        }

        List<Map<String, Object>> rows = new ArrayList<>();
        for (Map.Entry<Integer, Totals> e : byTherapist.entrySet()) {
            Therapist t = therapists.get(e.getKey());
            Map<String, Object> row = e.getValue().toMap();
            row.put("therapistId", t.getId());
            row.put("name", t.getUser().getFullName());
            row.put("slug", t.getSlug());
            row.put("photoUrl", t.getPhotoUrl());
            rows.add(row);
        }
        rows.sort(Comparator.comparing((Map<String, Object> r) -> (Integer) r.get("sessions")).reversed()
                .thenComparing(r -> String.valueOf(r.get("name"))));

        Map<String, Object> globalMap = global.toMap();
        globalMap.put("activeTherapists", byTherapist.values().stream().filter(x -> x.sessions > 0).count());

        // Serie temporal (día por día para semana/mes, mes por mes para año), global o de una terapeuta.
        List<Map<String, Object>> series = new ArrayList<>();
        LocalDate cursor = fromDate;
        while (cursor.isBefore(toDate)) {
            LocalDate next = period == Period.YEAR ? cursor.plusMonths(1) : cursor.plusDays(1);
            LocalDateTime bFrom = cursor.atStartOfDay();
            LocalDateTime bTo = next.atStartOfDay();
            Totals bucket = new Totals();
            for (Appointment a : appointments) {
                if (therapistId != null && !a.getTherapist().getId().equals(therapistId)) continue;
                if (!a.getStartAt().isBefore(bFrom) && a.getStartAt().isBefore(bTo)) bucket.add(a, now);
            }
            Map<String, Object> point = bucket.toMap();
            point.put("date", cursor.toString());
            point.put("label", period == Period.YEAR
                    ? cursor.getMonth().getDisplayName(TextStyle.SHORT, ES)
                    : (period == Period.WEEK
                        ? cursor.getDayOfWeek().getDisplayName(TextStyle.SHORT, ES) + " " + cursor.getDayOfMonth()
                        : String.valueOf(cursor.getDayOfMonth())));
            series.add(point);
            cursor = next;
        }

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("period", period.name());
        result.put("from", fromDate.toString());
        result.put("to", toDate.minusDays(1).toString()); // inclusive, para mostrar
        result.put("previousDate", (switch (period) {
            case WEEK -> fromDate.minusWeeks(1);
            case MONTH -> fromDate.minusMonths(1);
            case YEAR -> fromDate.minusYears(1);
        }).toString());
        result.put("nextDate", toDate.toString());
        result.put("isCurrent", !now.toLocalDate().isBefore(fromDate) && now.toLocalDate().isBefore(toDate));
        result.put("global", globalMap);
        result.put("therapists", rows);
        result.put("seriesTherapistId", therapistId);
        result.put("series", series);
        return result;
    }

    private static class Totals {
        int sessions;
        int upcoming;
        int cancelled;
        int paidSessions;
        final Map<String, Long> revenueCents = new TreeMap<>();
        final Set<Integer> clients = new HashSet<>();

        void add(Appointment a, LocalDateTime now) {
            if (a.getStatus() == Appointment.AppointmentStatus.CANCELLED) {
                cancelled++;
                return;
            }
            sessions++;
            if (a.getStartAt().isAfter(now)) upcoming++;
            clients.add(a.getUser().getId());
            int cents = a.getPriceAmountCents() != null ? a.getPriceAmountCents() : 0;
            if (cents > 0) {
                paidSessions++;
                String currency = a.getCurrency() != null ? a.getCurrency() : "ARS";
                revenueCents.merge(currency, (long) cents, Long::sum);
            }
        }

        Map<String, Object> toMap() {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("sessions", sessions);
            m.put("upcoming", upcoming);
            m.put("cancelled", cancelled);
            m.put("paidSessions", paidSessions);
            m.put("uniqueClients", clients.size());
            m.put("revenueCents", new LinkedHashMap<>(revenueCents));
            return m;
        }
    }
}
