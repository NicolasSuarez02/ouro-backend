package com.ouro.service;

import com.ouro.dto.AppointmentDTO;
import com.ouro.entity.Appointment;
import com.ouro.entity.Client;
import com.ouro.entity.TherapistSpecialty;
import com.ouro.entity.TimeSlot;
import com.ouro.entity.User;
import com.ouro.repository.AppointmentRepository;
import com.ouro.repository.TherapistRepository;
import com.ouro.repository.TimeSlotRepository;
import com.ouro.repository.UserRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.Optional;
import java.util.stream.Collectors;

@Service
public class AppointmentService {

    private static final Logger log = LoggerFactory.getLogger(AppointmentService.class);

    private final AppointmentRepository appointmentRepository;
    private final TimeSlotRepository timeSlotRepository;
    private final TherapistRepository therapistRepository;
    private final UserRepository userRepository;
    private final PaymentService paymentService;
    private final ZoomService zoomService;
    private final EmailService emailService;
    private final GoogleCalendarService googleCalendarService;

    private static final ZoneId ART = ZoneId.of("America/Argentina/Buenos_Aires");
    private static final DateTimeFormatter DATE_FMT = DateTimeFormatter.ofPattern("dd/MM/yyyy");
    private static final DateTimeFormatter TIME_FMT = DateTimeFormatter.ofPattern("HH:mm");

    @Autowired
    public AppointmentService(AppointmentRepository appointmentRepository,
                              TimeSlotRepository timeSlotRepository,
                              TherapistRepository therapistRepository,
                              UserRepository userRepository,
                              PaymentService paymentService,
                              ZoomService zoomService,
                              EmailService emailService,
                              GoogleCalendarService googleCalendarService) {
        this.appointmentRepository = appointmentRepository;
        this.timeSlotRepository = timeSlotRepository;
        this.therapistRepository = therapistRepository;
        this.userRepository = userRepository;
        this.paymentService = paymentService;
        this.zoomService = zoomService;
        this.emailService = emailService;
        this.googleCalendarService = googleCalendarService;
    }

    /**
     * Días del mes que tienen al menos un time slot FREE para el terapeuta.
     * Retorna lista de fechas "yyyy-MM-dd".
     */
    @Transactional(readOnly = true)
    public List<String> getAvailableDaysInMonth(Integer therapistId, int year, int month, String specialtyName) {
        LocalDate startOfMonth = LocalDate.of(year, month, 1);
        LocalDate endOfMonth = startOfMonth.withDayOfMonth(startOfMonth.lengthOfMonth());

        LocalDateTime from = startOfMonth.atStartOfDay();
        LocalDateTime until = endOfMonth.atTime(23, 59, 59);

        com.ouro.entity.Therapist therapist = therapistRepository.findById(therapistId)
                .orElseThrow(() -> new RuntimeException("Terapeuta no encontrado"));
        int leadHours = getLeadHours(therapist, specialtyName);
        LocalDateTime minStartAt = LocalDateTime.now(ART).plusHours(leadHours);

        return timeSlotRepository
                .findByTherapistIdAndStatusAndStartAtBetween(
                        therapistId, TimeSlot.SlotStatus.FREE, from, until)
                .stream()
                .filter(slot -> slot.getStartAt().isAfter(minStartAt))
                .map(slot -> slot.getStartAt().toLocalDate().toString())
                .distinct()
                .sorted()
                .collect(Collectors.toList());
    }

    /**
     * Slots FREE disponibles de un terapeuta para un día específico.
     */
    @Transactional(readOnly = true)
    public List<AppointmentDTO.SlotResponse> getAvailableSlotsForDay(Integer therapistId, LocalDate date, String specialtyName) {
        LocalDateTime from = date.atStartOfDay();
        LocalDateTime until = date.atTime(23, 59, 59);

        com.ouro.entity.Therapist therapist = therapistRepository.findById(therapistId)
                .orElseThrow(() -> new RuntimeException("Terapeuta no encontrado"));
        int leadHours = getLeadHours(therapist, specialtyName);
        LocalDateTime minStartAt = LocalDateTime.now(ART).plusHours(leadHours);

        return timeSlotRepository
                .findByTherapistIdAndStatusAndStartAtBetween(
                        therapistId, TimeSlot.SlotStatus.FREE, from, until)
                .stream()
                .filter(slot -> slot.getStartAt().isAfter(minStartAt))
                .map(AppointmentDTO.SlotResponse::new)
                .sorted((a, b) -> a.getStartTime().compareTo(b.getStartTime()))
                .collect(Collectors.toList());
    }

    /**
     * Regenera la URL de pago para un turno que está en PENDING_PAYMENT.
     * Solo puede pedirlo el usuario dueño del turno.
     */
    @Transactional(readOnly = true)
    public String getPaymentLink(Integer appointmentId, Integer userId) {
        Appointment appointment = appointmentRepository.findById(appointmentId)
                .orElseThrow(() -> new RuntimeException("Turno no encontrado"));

        if (!appointment.getUser().getId().equals(userId)) {
            throw new RuntimeException("No tenés permiso para ver este turno");
        }
        if (appointment.getStatus() != Appointment.AppointmentStatus.PENDING_PAYMENT) {
            throw new RuntimeException("El turno no está pendiente de pago");
        }

        try {
            String therapistToken = appointment.getTherapist().getMpAccessToken();
            return paymentService.createPaymentPreference(appointment, therapistToken);
        } catch (Exception e) {
            throw new RuntimeException("No se pudo generar el link de pago: " + e.getMessage());
        }
    }

    private void notifyTherapistOfNewAppointment(Appointment appointment) {
        try {
            User client = appointment.getUser();
            Client clientProfile = client.getClient();

            String birthDate = null;
            String birthTime = null;
            if (clientProfile != null) {
                if (clientProfile.getDateOfBirth() != null) {
                    birthDate = clientProfile.getDateOfBirth().toLocalDateTime().toLocalDate()
                            .format(DateTimeFormatter.ofPattern("dd/MM/yyyy"));
                }
                if (clientProfile.getTimeOfBirth() != null) {
                    birthTime = clientProfile.getTimeOfBirth().format(TIME_FMT);
                }
            }

            String appointmentDate = appointment.getStartAt().atZone(ART).format(DATE_FMT);
            String appointmentTime = appointment.getStartAt().atZone(ART).format(TIME_FMT);

            emailService.sendNewAppointmentNotificationToTherapist(
                    appointment.getTherapist().getUser().getEmail(),
                    client.getFullName(),
                    client.getEmail(),
                    client.getPhone(),
                    birthDate,
                    birthTime,
                    appointment.getSpecialtyName(),
                    appointmentDate,
                    appointmentTime
            );
        } catch (Exception e) {
            log.error("Error al notificar al terapeuta sobre turno {}: {}", appointment.getId(), e.getMessage());
        }
    }

    private void notifyClientOfNewAppointment(Appointment appointment) {
        try {
            String appointmentDate = appointment.getStartAt().atZone(ART).format(DATE_FMT);
            String appointmentTime = appointment.getStartAt().atZone(ART).format(TIME_FMT);

            emailService.sendAppointmentConfirmationToClient(
                    appointment.getUser().getEmail(),
                    appointment.getUser().getFullName(),
                    appointment.getTherapist().getUser().getFullName(),
                    appointmentDate,
                    appointmentTime,
                    appointment.getSpecialtyName()
            );
        } catch (Exception e) {
            log.error("Error al notificar al cliente sobre turno {}: {}", appointment.getId(), e.getMessage());
        }
    }

    private void notifyClientOfReschedule(LocalDateTime oldStartAt, Appointment appointment) {
        try {
            String oldDate = oldStartAt.atZone(ART).format(DATE_FMT);
            String oldTime = oldStartAt.atZone(ART).format(TIME_FMT);
            String newDate = appointment.getStartAt().atZone(ART).format(DATE_FMT);
            String newTime = appointment.getStartAt().atZone(ART).format(TIME_FMT);

            emailService.sendAppointmentRescheduledToClient(
                    appointment.getUser().getEmail(),
                    appointment.getUser().getFullName(),
                    appointment.getTherapist().getUser().getFullName(),
                    oldDate, oldTime, newDate, newTime,
                    appointment.getSpecialtyName()
            );
        } catch (Exception e) {
            log.error("Error al notificar al cliente sobre reprogramación del turno {}: {}", appointment.getId(), e.getMessage());
        }
    }

    /**
     * Crea el evento del turno en el Google Calendar del terapeuta y del cliente, cada uno de
     * forma independiente y solo si conectaron su cuenta (GoogleCalendarService ya maneja el
     * caso "no conectado" devolviendo vacío sin lanzar excepción).
     */
    private void syncGoogleCalendarForNewAppointment(Appointment appointment) {
        try {
            googleCalendarService.createEvent(appointment.getTherapist().getUser(), appointment, true)
                    .ifPresent(appointment::setGoogleEventIdTherapist);
            googleCalendarService.createEvent(appointment.getUser(), appointment, false)
                    .ifPresent(appointment::setGoogleEventIdClient);

            appointmentRepository.save(appointment);
        } catch (Exception e) {
            log.error("Error sincronizando Google Calendar para turno {}: {}", appointment.getId(), e.getMessage());
        }
    }

    private void deleteGoogleCalendarEvents(Appointment appointment) {
        try {
            if (appointment.getGoogleEventIdTherapist() != null) {
                googleCalendarService.deleteEvent(appointment.getTherapist().getUser(), appointment.getGoogleEventIdTherapist());
            }
            if (appointment.getGoogleEventIdClient() != null) {
                googleCalendarService.deleteEvent(appointment.getUser(), appointment.getGoogleEventIdClient());
            }
        } catch (Exception e) {
            log.error("Error borrando eventos de Google Calendar para turno {}: {}", appointment.getId(), e.getMessage());
        }
    }

    /**
     * Mueve los eventos de Google Calendar al nuevo horario. Si alguno de los dos no tenía evento
     * (por ejemplo, conectó Google después de reservar), se le crea uno con el horario nuevo.
     */
    private void updateGoogleCalendarEvents(Appointment appointment) {
        try {
            boolean created = false;
            if (appointment.getGoogleEventIdTherapist() != null) {
                googleCalendarService.updateEventTime(appointment.getTherapist().getUser(),
                        appointment.getGoogleEventIdTherapist(), appointment.getStartAt(), appointment.getEndAt());
            } else {
                Optional<String> id = googleCalendarService.createEvent(appointment.getTherapist().getUser(), appointment, true);
                if (id.isPresent()) { appointment.setGoogleEventIdTherapist(id.get()); created = true; }
            }
            if (appointment.getGoogleEventIdClient() != null) {
                googleCalendarService.updateEventTime(appointment.getUser(),
                        appointment.getGoogleEventIdClient(), appointment.getStartAt(), appointment.getEndAt());
            } else {
                Optional<String> id = googleCalendarService.createEvent(appointment.getUser(), appointment, false);
                if (id.isPresent()) { appointment.setGoogleEventIdClient(id.get()); created = true; }
            }
            if (created) appointmentRepository.save(appointment);
        } catch (Exception e) {
            log.error("Error actualizando eventos de Google Calendar para turno {}: {}", appointment.getId(), e.getMessage());
        }
    }

    private int getLeadHours(com.ouro.entity.Therapist therapist, String specialtyName) {
        int defaultHours = therapist.getMinBookingLeadHours() != null ? therapist.getMinBookingLeadHours() : 1;
        if (specialtyName == null || specialtyName.isBlank()) return defaultHours;
        return therapist.getSpecialties().stream()
                .filter(s -> s.getName().equalsIgnoreCase(specialtyName))
                .findFirst()
                .map(TherapistSpecialty::getMinBookingLeadHours)
                .orElse(defaultHours);
    }

    /**
     * El usuario reserva un turno seleccionando un time slot.
     * Si el terapeuta tiene precio > 0, el turno queda en PENDING_PAYMENT
     * y se retorna una URL de pago de Mercado Pago.
     * El userId viene del JWT (extraído en el controller).
     */
    @Transactional
    public AppointmentDTO.AppointmentResponse bookAppointment(AppointmentDTO.BookAppointmentRequest request, Integer userId) {
        TimeSlot slot = timeSlotRepository.findByIdForUpdate(request.getTimeSlotId())
                .orElseThrow(() -> new RuntimeException("Turno no encontrado con id: " + request.getTimeSlotId()));

        if (slot.getStatus() != TimeSlot.SlotStatus.FREE) {
            throw new RuntimeException("El turno ya no está disponible");
        }

        User user = userRepository.findById(userId)
                .orElseThrow(() -> new RuntimeException("Usuario no encontrado con id: " + userId));

        String rawSpecialty = (request.getSpecialtyName() != null && !request.getSpecialtyName().isBlank())
                ? request.getSpecialtyName() : null;

        List<TherapistSpecialty> specList = slot.getTherapist().getSpecialties();
        Integer price;
        String specialtyName;
        if (rawSpecialty != null) {
            specialtyName = rawSpecialty;
            price = specList.stream()
                    .filter(s -> s.getName().equalsIgnoreCase(specialtyName))
                    .findFirst()
                    .map(TherapistSpecialty::getPriceAmountCents)
                    .orElse(0);
        } else if (specList.size() == 1) {
            specialtyName = specList.get(0).getName();
            price = specList.get(0).getPriceAmountCents();
        } else {
            specialtyName = null;
            price = 0;
        }

        if (price > 0) {
            // Sesión de pago: crear preferencia MP sin bloquear el slot.
            // El appointment se crea recién cuando el webhook confirma el pago.
            AppointmentDTO.AppointmentResponse response = new AppointmentDTO.AppointmentResponse();
            try {
                String paymentUrl = paymentService.createBookingPreference(
                        slot.getId(), userId, specialtyName, price,
                        slot.getTherapist().getPriceCurrency(),
                        slot.getTherapist().getUser().getFullName(),
                        slot.getTherapist().getId(),
                        user.getEmail(),
                        slot.getTherapist().getMpAccessToken());
                response.setPaymentUrl(paymentUrl);
            } catch (Exception e) {
                log.error("Error al crear preferencia MP: {}", e.getMessage());
                throw new RuntimeException("No se pudo iniciar el proceso de pago. Intentá nuevamente.");
            }
            return response;
        }

        // Sesión gratuita: reservar directo
        Appointment appointment = new Appointment();
        appointment.setTherapist(slot.getTherapist());
        appointment.setUser(user);
        appointment.setStartAt(slot.getStartAt());
        appointment.setEndAt(slot.getEndAt());
        appointment.setStatus(Appointment.AppointmentStatus.RESERVED);
        appointment.setPriceAmountCents(0);
        appointment.setCurrency(slot.getTherapist().getPriceCurrency());
        appointment.setNotes(request.getNotes());
        if (specialtyName != null) appointment.setSpecialtyName(specialtyName);

        Appointment savedAppointment = appointmentRepository.save(appointment);
        slot.setStatus(TimeSlot.SlotStatus.RESERVED);
        slot.setAppointment(savedAppointment);
        timeSlotRepository.save(slot);

        syncGoogleCalendarForNewAppointment(savedAppointment);
        notifyClientOfNewAppointment(savedAppointment);

        return new AppointmentDTO.AppointmentResponse(savedAppointment);
    }

    /**
     * Crea un appointment RESERVED a partir del externalReference del webhook MP.
     * Formato: BOOK|{slotId}|{userId}|{priceAmountCents}|{currency}|{encodedSpecialty}
     */
    @Transactional
    public void createAppointmentFromBookingRef(String externalRef) {
        String[] parts = externalRef.split("\\|", 6);
        if (parts.length < 5) {
            log.error("externalRef inválido: {}", externalRef);
            return;
        }
        Integer slotId = Integer.parseInt(parts[1]);
        Integer userId = Integer.parseInt(parts[2]);
        Integer priceAmountCents = Integer.parseInt(parts[3]);
        String currency = parts[4];
        String specialtyName = null;
        if (parts.length > 5 && !parts[5].isBlank()) {
            specialtyName = URLDecoder.decode(parts[5], StandardCharsets.UTF_8);
        }

        TimeSlot slot = timeSlotRepository.findByIdForUpdate(slotId)
                .orElseThrow(() -> new RuntimeException("Slot no encontrado: " + slotId));

        if (slot.getStatus() != TimeSlot.SlotStatus.FREE) {
            log.error("Slot {} ya no está libre al confirmar pago. Requiere revisión manual.", slotId);
            return;
        }

        User user = userRepository.findById(userId)
                .orElseThrow(() -> new RuntimeException("Usuario no encontrado: " + userId));

        Appointment saved = createPaidAppointment(slot, user, specialtyName, priceAmountCents, currency,
                "MERCADOPAGO", null, null);
        log.info("Appointment {} creado desde pago confirmado (slot {})", saved.getId(), slotId);
    }

    /**
     * Crea el turno RESERVED de un pago confirmado, bloquea el horario y notifica.
     * Lo usan Mercado Pago y PayPal. El que llama ya bloqueó el slot (findByIdForUpdate)
     * y verificó que está FREE.
     */
    @Transactional
    public Appointment createPaidAppointment(TimeSlot slot, User user, String specialtyName,
                                             Integer amountCents, String currency, String provider,
                                             String paypalOrderId, String notes) {
        Appointment appointment = new Appointment();
        appointment.setTherapist(slot.getTherapist());
        appointment.setUser(user);
        appointment.setStartAt(slot.getStartAt());
        appointment.setEndAt(slot.getEndAt());
        appointment.setStatus(Appointment.AppointmentStatus.RESERVED);
        appointment.setPriceAmountCents(amountCents);
        appointment.setCurrency(currency);
        appointment.setPaymentProvider(provider);
        appointment.setPaypalOrderId(paypalOrderId);
        appointment.setNotes(notes);
        if (specialtyName != null) appointment.setSpecialtyName(specialtyName);

        Appointment saved = appointmentRepository.save(appointment);
        slot.setStatus(TimeSlot.SlotStatus.RESERVED);
        slot.setAppointment(saved);
        timeSlotRepository.save(slot);

        notifyTherapistOfNewAppointment(saved);
        notifyClientOfNewAppointment(saved);
        syncGoogleCalendarForNewAppointment(saved);
        return saved;
    }

    /**
     * Cancela un turno pagado cuyo cobro PayPal terminó rechazado (captura PENDING → DENIED)
     * y libera el horario. No pide permisos: lo llama el webhook ya verificado.
     */
    @Transactional
    public void cancelUnpaidAppointment(Integer appointmentId) {
        appointmentRepository.findById(appointmentId).ifPresent(appointment -> {
            if (appointment.getStatus() == Appointment.AppointmentStatus.CANCELLED) return;
            appointment.setStatus(Appointment.AppointmentStatus.CANCELLED);
            appointmentRepository.save(appointment);
            timeSlotRepository.findByAppointmentId(appointmentId).ifPresent(slot -> {
                slot.setStatus(TimeSlot.SlotStatus.FREE);
                slot.setAppointment(null);
                timeSlotRepository.save(slot);
            });
            deleteGoogleCalendarEvents(appointment);
        });
    }

    /** Precio y nombre de la especialidad elegida, con la misma regla que bookAppointment. */
    public TherapistSpecialty resolveSpecialty(com.ouro.entity.Therapist therapist, String requestedName) {
        List<TherapistSpecialty> specList = therapist.getSpecialties();
        if (requestedName != null && !requestedName.isBlank()) {
            return specList.stream()
                    .filter(s -> s.getName().equalsIgnoreCase(requestedName))
                    .findFirst()
                    .orElse(null);
        }
        return specList.size() == 1 ? specList.get(0) : null;
    }

    public int leadHoursFor(com.ouro.entity.Therapist therapist, String specialtyName) {
        return getLeadHours(therapist, specialtyName);
    }

    /**
     * Confirma el pago de un turno: cambia status a RESERVED y crea el meeting de Zoom.
     * Llamado desde el webhook de Mercado Pago o desde el endpoint de simulación.
     */
    @Transactional
    public AppointmentDTO.AppointmentResponse confirmPayment(Integer appointmentId) {
        Appointment appointment = appointmentRepository.findById(appointmentId)
                .orElseThrow(() -> new RuntimeException("Turno no encontrado con id: " + appointmentId));

        if (appointment.getStatus() != Appointment.AppointmentStatus.PENDING_PAYMENT) {
            return new AppointmentDTO.AppointmentResponse(appointment);
        }

        appointment.setStatus(Appointment.AppointmentStatus.RESERVED);

        Appointment saved = appointmentRepository.save(appointment);

        // Notificar al terapeuta con los datos del cliente
        notifyTherapistOfNewAppointment(saved);
        notifyClientOfNewAppointment(saved);
        syncGoogleCalendarForNewAppointment(saved);

        return new AppointmentDTO.AppointmentResponse(saved);
    }

    /**
     * Retorna un turno por ID. Solo puede verlo el usuario dueño, el terapeuta o un admin.
     */
    @Transactional(readOnly = true)
    public AppointmentDTO.AppointmentResponse getTurnoPorId(Integer id, Integer requestingUserId) {
        Appointment appointment = appointmentRepository.findById(id)
                .orElseThrow(() -> new RuntimeException("Turno no encontrado con id: " + id));

        boolean isOwner = appointment.getUser().getId().equals(requestingUserId);
        boolean isTherapist = appointment.getTherapist().getUser().getId().equals(requestingUserId);

        if (!isOwner && !isTherapist) {
            User requesting = userRepository.findById(requestingUserId)
                    .orElseThrow(() -> new RuntimeException("Usuario no encontrado"));
            if (requesting.getRole() != User.Role.ADMIN) {
                throw new RuntimeException("No tenés permiso para ver este turno");
            }
        }

        return new AppointmentDTO.AppointmentResponse(appointment);
    }

    /**
     * Cancela un turno. Solo puede hacerlo el usuario que lo reservó o el terapeuta.
     */
    @Transactional
    public AppointmentDTO.AppointmentResponse cancelAppointment(Integer appointmentId, Integer userId) {
        Appointment appointment = appointmentRepository.findById(appointmentId)
                .orElseThrow(() -> new RuntimeException("Turno no encontrado con id: " + appointmentId));

        boolean isOwner = appointment.getUser().getId().equals(userId);
        boolean isTherapist = appointment.getTherapist().getUser().getId().equals(userId);

        if (!isOwner && !isTherapist) {
            throw new RuntimeException("No tenés permiso para cancelar este turno");
        }

        if (appointment.getStatus() == Appointment.AppointmentStatus.CANCELLED) {
            throw new RuntimeException("El turno ya está cancelado");
        }

        appointment.setStatus(Appointment.AppointmentStatus.CANCELLED);
        appointmentRepository.save(appointment);

        // Liberar el time slot
        timeSlotRepository.findByAppointmentId(appointmentId).ifPresent(slot -> {
            slot.setStatus(TimeSlot.SlotStatus.FREE);
            slot.setAppointment(null);
            timeSlotRepository.save(slot);
        });

        deleteGoogleCalendarEvents(appointment);

        return new AppointmentDTO.AppointmentResponse(appointment);
    }

    /**
     * Marca un turno como completado. Solo puede hacerlo el terapeuta del turno.
     */
    @Transactional
    public AppointmentDTO.AppointmentResponse completeAppointment(Integer appointmentId, Integer userId) {
        Appointment appointment = appointmentRepository.findById(appointmentId)
                .orElseThrow(() -> new RuntimeException("Turno no encontrado con id: " + appointmentId));

        boolean isTherapist = appointment.getTherapist().getUser().getId().equals(userId);
        if (!isTherapist) {
            throw new RuntimeException("Solo el terapeuta puede marcar el turno como completado");
        }

        if (appointment.getStatus() == Appointment.AppointmentStatus.CANCELLED) {
            throw new RuntimeException("No se puede completar un turno cancelado");
        }

        appointment.setStatus(Appointment.AppointmentStatus.COMPLETED);
        return new AppointmentDTO.AppointmentResponse(appointmentRepository.save(appointment));
    }

    /**
     * Historial de turnos de un usuario, separados en próximos y pasados.
     */
    @Transactional(readOnly = true)
    public AppointmentDTO.AgendaResponse getAppointmentsByUser(Integer userId, Integer requestingUserId) {
        if (!userId.equals(requestingUserId)) {
            User requesting = userRepository.findById(requestingUserId)
                    .orElseThrow(() -> new RuntimeException("Usuario no encontrado"));
            if (requesting.getRole() != User.Role.ADMIN) {
                throw new RuntimeException("No tenés permiso para ver estos turnos");
            }
        }
        LocalDateTime now = LocalDateTime.now(ART);
        List<AppointmentDTO.AppointmentResponse> all = appointmentRepository
                .findByUserIdOrderByStartAtDesc(userId).stream()
                .map(AppointmentDTO.AppointmentResponse::new)
                .collect(Collectors.toList());

        List<AppointmentDTO.AppointmentResponse> upcoming = all.stream()
                .filter(a -> !a.getStatus().equals("CANCELLED") && !a.getStatus().equals("COMPLETED")
                        && a.getStartAt() != null && LocalDateTime.parse(a.getStartAt()).isAfter(now.minusHours(2)))
                .sorted((a, b) -> a.getStartAt().compareTo(b.getStartAt()))
                .collect(Collectors.toList());

        List<AppointmentDTO.AppointmentResponse> past = all.stream()
                .filter(a -> a.getStatus().equals("CANCELLED") || a.getStatus().equals("COMPLETED")
                        || (a.getStartAt() != null && !LocalDateTime.parse(a.getStartAt()).isAfter(now.minusHours(2))))
                .collect(Collectors.toList());

        return new AppointmentDTO.AgendaResponse(upcoming, past);
    }

    /**
     * Agenda de un terapeuta separada en próximos y pasados. Solo puede verla el propio terapeuta o un admin.
     */
    @Transactional(readOnly = true)
    public AppointmentDTO.AgendaResponse getAppointmentsByTherapist(Integer therapistId, Integer requestingUserId) {
        therapistRepository.findById(therapistId)
                .orElseThrow(() -> new RuntimeException("Terapeuta no encontrado con id: " + therapistId));

        User requesting = userRepository.findById(requestingUserId)
                .orElseThrow(() -> new RuntimeException("Usuario no encontrado"));

        boolean isTherapist = therapistRepository.findById(therapistId)
                .map(t -> t.getUser().getId().equals(requestingUserId))
                .orElse(false);

        if (!isTherapist && requesting.getRole() != User.Role.ADMIN) {
            throw new RuntimeException("No tenés permiso para ver la agenda de este terapeuta");
        }

        LocalDateTime now = LocalDateTime.now(ART);
        List<AppointmentDTO.AppointmentResponse> all = appointmentRepository
                .findByTherapistIdOrderByStartAtAsc(therapistId).stream()
                .map(AppointmentDTO.AppointmentResponse::new)
                .collect(Collectors.toList());

        List<AppointmentDTO.AppointmentResponse> upcoming = all.stream()
                .filter(a -> !a.getStatus().equals("CANCELLED") && !a.getStatus().equals("COMPLETED")
                        && a.getStartAt() != null && LocalDateTime.parse(a.getStartAt()).isAfter(now.minusHours(2)))
                .collect(Collectors.toList());

        List<AppointmentDTO.AppointmentResponse> past = all.stream()
                .filter(a -> a.getStatus().equals("CANCELLED") || a.getStatus().equals("COMPLETED")
                        || (a.getStartAt() != null && !LocalDateTime.parse(a.getStartAt()).isAfter(now.minusHours(2))))
                .sorted((a, b) -> b.getStartAt().compareTo(a.getStartAt()))
                .collect(Collectors.toList());

        return new AppointmentDTO.AgendaResponse(upcoming, past);
    }

    /**
     * El terapeuta reprograma un turno a un nuevo slot libre de su agenda.
     * Libera el slot anterior y limpia las URLs de Zoom (se regeneran al iniciar sesión).
     */
    @Transactional
    public AppointmentDTO.AppointmentResponse rescheduleAppointment(Integer appointmentId, Integer newTimeSlotId,
                                                                    LocalDateTime newStartAt, Integer userId) {
        Appointment appointment = appointmentRepository.findById(appointmentId)
                .orElseThrow(() -> new RuntimeException("Turno no encontrado"));

        boolean isTherapist = appointment.getTherapist().getUser().getId().equals(userId);
        if (!isTherapist) {
            throw new RuntimeException("Solo el terapeuta puede reprogramar el turno");
        }

        if (appointment.getStatus() != Appointment.AppointmentStatus.RESERVED) {
            throw new RuntimeException("Solo se pueden reprogramar turnos con estado Reservado");
        }

        TimeSlot newSlot = resolveTargetSlot(appointment, newTimeSlotId, newStartAt, appointmentId);

        // Liberar slot viejo. Si se pisa con el horario nuevo (ej. adelantar media hora) queda
        // bloqueado en vez de libre, para que ningún cliente pueda reservar encima del turno.
        timeSlotRepository.findByAppointmentId(appointmentId).ifPresent(oldSlot -> {
            boolean overlapsNew = oldSlot.getStartAt().isBefore(newSlot.getEndAt())
                    && oldSlot.getEndAt().isAfter(newSlot.getStartAt());
            oldSlot.setStatus(overlapsNew ? TimeSlot.SlotStatus.BLOCKED : TimeSlot.SlotStatus.FREE);
            oldSlot.setAppointment(null);
            timeSlotRepository.save(oldSlot);
        });

        // Actualizar turno con nueva fecha/hora y limpiar Zoom (se crea al iniciar sesión)
        LocalDateTime oldStartAt = appointment.getStartAt();
        appointment.setStartAt(newSlot.getStartAt());
        appointment.setEndAt(newSlot.getEndAt());
        appointment.setZoomMeetingId(null);
        appointment.setZoomJoinUrl(null);
        appointment.setZoomStartUrl(null);

        Appointment saved = appointmentRepository.save(appointment);

        // Reservar slot nuevo
        newSlot.setStatus(TimeSlot.SlotStatus.RESERVED);
        newSlot.setAppointment(saved);
        timeSlotRepository.save(newSlot);

        updateGoogleCalendarEvents(saved);
        notifyClientOfReschedule(oldStartAt, saved);

        log.info("Turno {} reprogramado al slot {} por terapeuta userId={}", appointmentId, newSlot.getId(), userId);
        return new AppointmentDTO.AppointmentResponse(saved);
    }

    /**
     * El terapeuta genera un turno nuevo con el mismo cliente a partir de un turno que fue
     * cancelado por error. El turno cancelado NO se modifica (queda como historial); se crea
     * un Appointment nuevo, sin pago, directamente en estado RESERVED.
     */
    @Transactional
    public AppointmentDTO.AppointmentResponse rebookCancelledAppointment(Integer cancelledAppointmentId, Integer newTimeSlotId,
                                                                         LocalDateTime newStartAt, Integer userId) {
        Appointment cancelled = appointmentRepository.findById(cancelledAppointmentId)
                .orElseThrow(() -> new RuntimeException("Turno no encontrado"));

        boolean isTherapist = cancelled.getTherapist().getUser().getId().equals(userId);
        if (!isTherapist) {
            throw new RuntimeException("Solo el terapeuta puede reprogramar el turno");
        }

        if (cancelled.getStatus() != Appointment.AppointmentStatus.CANCELLED) {
            throw new RuntimeException("Solo se pueden reprogramar turnos cancelados");
        }

        // El turno cancelado ya no tiene slot asociado, así que no hay nada que excluir
        TimeSlot newSlot = resolveTargetSlot(cancelled, newTimeSlotId, newStartAt, null);

        Appointment appointment = new Appointment();
        appointment.setTherapist(cancelled.getTherapist());
        appointment.setUser(cancelled.getUser());
        appointment.setStartAt(newSlot.getStartAt());
        appointment.setEndAt(newSlot.getEndAt());
        appointment.setStatus(Appointment.AppointmentStatus.RESERVED);
        appointment.setPriceAmountCents(cancelled.getPriceAmountCents());
        appointment.setCurrency(cancelled.getCurrency());
        appointment.setSpecialtyName(cancelled.getSpecialtyName());
        appointment.setNotes(cancelled.getNotes());

        Appointment saved = appointmentRepository.save(appointment);

        newSlot.setStatus(TimeSlot.SlotStatus.RESERVED);
        newSlot.setAppointment(saved);
        timeSlotRepository.save(newSlot);

        syncGoogleCalendarForNewAppointment(saved);
        notifyClientOfRebookedAppointment(cancelled, saved);

        log.info("Turno {} generado a partir del cancelado {} por terapeuta userId={}", saved.getId(), cancelledAppointmentId, userId);
        return new AppointmentDTO.AppointmentResponse(saved);
    }

    /**
     * Resuelve el horario destino al reprogramar. Puede ser un slot existente de la agenda
     * (newTimeSlotId) o una fecha/hora libre elegida por la terapeuta (newStartAt, hora ART),
     * aunque no exista como slot o esté dentro de la anticipación mínima.
     *
     * Con hora libre: si ya hay un slot libre o bloqueado exactamente en ese horario se reutiliza;
     * si no, se crea uno con la misma duración del turno. Los slots libres que se pisan con el
     * nuevo horario se bloquean (se pueden restaurar después) para que nadie reserve encima.
     * Falla solo si se superpone con otro turno reservado.
     *
     * @param ownAppointmentId turno que se está moviendo: su propio slot no cuenta como conflicto
     */
    private TimeSlot resolveTargetSlot(Appointment appointment, Integer newTimeSlotId,
                                       LocalDateTime newStartAt, Integer ownAppointmentId) {
        Integer therapistId = appointment.getTherapist().getId();

        if (newTimeSlotId != null) {
            TimeSlot slot = timeSlotRepository.findByIdForUpdate(newTimeSlotId)
                    .orElseThrow(() -> new RuntimeException("El slot seleccionado no existe"));
            if (slot.getStatus() != TimeSlot.SlotStatus.FREE) {
                throw new RuntimeException("El horario seleccionado ya no está disponible");
            }
            if (!slot.getTherapist().getId().equals(therapistId)) {
                throw new RuntimeException("El slot no pertenece a tu agenda");
            }
            return slot;
        }

        if (newStartAt == null) {
            throw new RuntimeException("Elegí un horario para el turno");
        }

        LocalDateTime start = newStartAt.withSecond(0).withNano(0);
        if (!start.isAfter(LocalDateTime.now(ART))) {
            throw new RuntimeException("El nuevo horario tiene que ser en el futuro");
        }
        if (ownAppointmentId != null && start.equals(appointment.getStartAt())) {
            throw new RuntimeException("El turno ya está en ese horario");
        }

        long minutes = java.time.Duration.between(appointment.getStartAt(), appointment.getEndAt()).toMinutes();
        if (minutes <= 0) minutes = 60;
        LocalDateTime end = start.plusMinutes(minutes);

        List<TimeSlot> overlapping = timeSlotRepository.findOverlapping(therapistId, start, end).stream()
                .filter(s -> ownAppointmentId == null || s.getAppointment() == null
                        || !s.getAppointment().getId().equals(ownAppointmentId))
                .collect(Collectors.toList());

        Optional<TimeSlot> conflict = overlapping.stream()
                .filter(s -> s.getStatus() == TimeSlot.SlotStatus.RESERVED)
                .findFirst();
        if (conflict.isPresent()) {
            throw new RuntimeException("Ya tenés otro turno reservado de "
                    + conflict.get().getStartAt().format(TIME_FMT) + " a "
                    + conflict.get().getEndAt().format(TIME_FMT) + " ese día");
        }

        Optional<TimeSlot> exact = overlapping.stream()
                .filter(s -> s.getStartAt().equals(start) && s.getEndAt().equals(end))
                .findFirst();

        // Bloquear los demás slots libres que se pisan con el horario nuevo
        for (TimeSlot s : overlapping) {
            if (exact.isPresent() && s.getId().equals(exact.get().getId())) continue;
            if (s.getStatus() == TimeSlot.SlotStatus.FREE) {
                s.setStatus(TimeSlot.SlotStatus.BLOCKED);
                timeSlotRepository.save(s);
            }
        }

        if (exact.isPresent()) {
            TimeSlot slot = timeSlotRepository.findByIdForUpdate(exact.get().getId())
                    .orElseThrow(() -> new RuntimeException("El horario seleccionado ya no está disponible"));
            if (slot.getStatus() == TimeSlot.SlotStatus.RESERVED) {
                throw new RuntimeException("El horario seleccionado ya no está disponible");
            }
            return slot;
        }

        TimeSlot slot = new TimeSlot();
        slot.setTherapist(appointment.getTherapist());
        slot.setStartAt(start);
        slot.setEndAt(end);
        slot.setStatus(TimeSlot.SlotStatus.FREE);
        return timeSlotRepository.save(slot);
    }

    private void notifyClientOfRebookedAppointment(Appointment cancelled, Appointment saved) {
        try {
            String oldDate = cancelled.getStartAt().atZone(ART).format(DATE_FMT);
            String oldTime = cancelled.getStartAt().atZone(ART).format(TIME_FMT);
            String newDate = saved.getStartAt().atZone(ART).format(DATE_FMT);
            String newTime = saved.getStartAt().atZone(ART).format(TIME_FMT);

            emailService.sendAppointmentRescheduledToClient(
                    saved.getUser().getEmail(),
                    saved.getUser().getFullName(),
                    saved.getTherapist().getUser().getFullName(),
                    oldDate, oldTime, newDate, newTime,
                    saved.getSpecialtyName()
            );
        } catch (Exception e) {
            log.error("Error al notificar al cliente sobre turno reprogramado {} (desde cancelado {}): {}",
                    saved.getId(), cancelled.getId(), e.getMessage());
        }
    }

    /**
     * Retorna un start_url fresco para el meeting de Zoom de un turno.
     * Solo puede llamarlo el terapeuta del turno (el start_url guardado vence ~2hs después de crearse).
     */
    @Transactional
    public String getFreshZoomStartUrl(Integer appointmentId, Integer requestingUserId) {
        Appointment appointment = appointmentRepository.findById(appointmentId)
                .orElseThrow(() -> new RuntimeException("Turno no encontrado con id: " + appointmentId));

        boolean isTherapist = appointment.getTherapist().getUser().getId().equals(requestingUserId);
        if (!isTherapist) {
            throw new RuntimeException("Solo el terapeuta puede obtener el link de inicio de sesión");
        }

        // Si hay un meeting existente, intentar refrescar el start_url sin recrearlo.
        // Recrear el meeting cambiaría el join_url, dejando al cliente en una sala distinta.
        String oldMeetingId = appointment.getZoomMeetingId();
        if (oldMeetingId != null && !oldMeetingId.isBlank()) {
            String freshStartUrl = zoomService.getStartUrl(oldMeetingId);
            if (freshStartUrl != null) {
                appointment.setZoomStartUrl(freshStartUrl);
                appointmentRepository.save(appointment);
                return freshStartUrl;
            }
            // Meeting ya no existe en Zoom → crear uno nuevo
        }

        ZoomService.ZoomMeetingUrls urls = zoomService.createMeeting(appointment);
        if (urls == null) {
            throw new RuntimeException("No se pudo obtener el link de inicio actualizado");
        }

        appointment.setZoomMeetingId(urls.meetingId());
        appointment.setZoomJoinUrl(urls.joinUrl());
        appointment.setZoomStartUrl(urls.startUrl());
        appointmentRepository.save(appointment);

        return urls.startUrl();
    }
}
