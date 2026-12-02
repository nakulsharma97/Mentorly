package com.mentorly.availability;

import com.mentorly.common.exception.ResourceNotFoundException;
import com.mentorly.booking.BookingRepository;
import com.mentorly.common.ApiResponse;
import com.mentorly.common.ProfileCompletionGuard;
import com.mentorly.session.SessionAutoCreationService;
import com.mentorly.session.SkillSession;
import com.mentorly.user.User;
import lombok.RequiredArgsConstructor;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.time.DateTimeException;
import java.time.DayOfWeek;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.time.temporal.TemporalAdjusters;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * REST controller exposing availability endpoints.
 */
@RestController
@RequestMapping("/api/v1/availability")
@RequiredArgsConstructor
public class AvailabilityController {

    /**
     * Slots per user are inherently few (a week of windows), but the endpoints
     * returned however many rows existed. Bound the read so a pathological
     * account cannot make every calendar request expensive.
     */
    private static final int MAX_SLOTS_PER_USER = 200;

    /** Upper bound for a computed overlap/response list. */
    private static final int MAX_SLOTS_RESPONSE = 200;

    private static final Logger LOG = LoggerFactory.getLogger(AvailabilityController.class);
    private static final DateTimeFormatter TIME_FMT = DateTimeFormatter.ofPattern("HH:mm");

    private final UserAvailabilitySlotRepository slotRepository;
    private final BookingRepository bookingRepository;
    private final SessionAutoCreationService sessionAutoCreationService;
    private final ProfileCompletionGuard profileCompletionGuard;

    @GetMapping("/my-slots")
    public ApiResponse<Page<SlotResponse>> mySlots(
            @AuthenticationPrincipal User user,
            @RequestParam(defaultValue = "0") int page,
            @RequestParam(defaultValue = "20") int size) {
        // Clamped: a negative page made PageRequest throw a 500.
        Page<SlotResponse> slots = slotRepository
                .findByUserIdAndActiveTrue(user.getId(),
                        PageRequest.of(Math.max(0, page), Math.min(Math.max(size, 1), 50)))
                .map(SlotResponse::fromEntity);
        return new ApiResponse<>("Availability slots fetched", slots);
    }

    @PostMapping("/my-slots")
    public ApiResponse<SlotResponse> createSlot(@AuthenticationPrincipal User user,
            @RequestBody SlotRequest req) {
        profileCompletionGuard.requireProfileCompleted(user,
                "Please complete your profile before setting your availability.");
        // Marketplace gate — only admin-APPROVED mentors may publish availability.
        if (!user.isApprovedMentor()) {
            throw new IllegalArgumentException(
                    "Your mentor profile is awaiting verification. You cannot publish availability "
                            + "until an admin approves your profile.");
        }
        LOG.info("createSlot called for userId={}, req={}", user != null ? user.getId() : null, req);
        validateSlotRequest(req);

        UserAvailabilitySlot slot = new UserAvailabilitySlot();
        slot.setUser(user);
        slot.setDayOfWeek(req.dayOfWeek());
        slot.setStartTime(req.startTime());
        slot.setEndTime(req.endTime());
        slot.setTimezone(req.timezone());
        slot.setActive(req.active() == null || req.active());
        UserAvailabilitySlot saved = slotRepository.save(slot);
        LOG.info("Availability slot saved id={} for userId={}", saved.getId(), user.getId());

        // Auto-create sessions from this availability slot
        try {
            List<SkillSession> autoSessions = sessionAutoCreationService.createSessionsFromSlot(saved, user);
            LOG.info("Auto-created {} sessions from availability slot id={}", autoSessions.size(), saved.getId());
        } catch (Exception e) {
            LOG.warn("Failed to auto-create sessions from availability slot id={}: {}", saved.getId(), e.getMessage());
        }

        return new ApiResponse<>("Availability slot created", SlotResponse.fromEntity(saved));
    }

    @PatchMapping("/my-slots/{id}")
    public ApiResponse<SlotResponse> updateSlot(@AuthenticationPrincipal User user,
            @PathVariable Long id, @RequestBody SlotRequest req) {
        profileCompletionGuard.requireProfileCompleted(user,
                "Please complete your profile before setting your availability.");
        // Marketplace gate — only admin-APPROVED mentors may publish availability.
        if (!user.isApprovedMentor()) {
            throw new IllegalArgumentException(
                    "Your mentor profile is awaiting verification. You cannot publish availability "
                            + "until an admin approves your profile.");
        }
        LOG.info("updateSlot called for userId={}, slotId={}", user.getId(), id);
        validateSlotRequest(req);

        UserAvailabilitySlot slot = slotRepository.findById(id)
                .orElseThrow(() -> new ResourceNotFoundException("Availability slot not found"));
        if (!slot.getUser().getId().equals(user.getId())) {
            throw new IllegalArgumentException("Cannot update another user's slot");
        }

        // The window this slot used to publish: sessions generated for it must
        // not survive a time change, or the mentor stays bookable in a window
        // they have withdrawn.
        Integer previousDayOfWeek = slot.getDayOfWeek();
        String previousStartTime = slot.getStartTime();
        String previousEndTime = slot.getEndTime();
        String previousTimezone = slot.getTimezone();

        slot.setDayOfWeek(req.dayOfWeek());
        slot.setStartTime(req.startTime());
        slot.setEndTime(req.endTime());
        slot.setTimezone(req.timezone());
        slot.setActive(req.active() == null || req.active());
        UserAvailabilitySlot saved = slotRepository.save(slot);
        LOG.info("Availability slot updated id={} for userId={}", saved.getId(), user.getId());

        boolean windowChanged = !java.util.Objects.equals(previousDayOfWeek, req.dayOfWeek())
                || !java.util.Objects.equals(previousStartTime, req.startTime())
                || !java.util.Objects.equals(previousEndTime, req.endTime())
                || !java.util.Objects.equals(previousTimezone, req.timezone());
        if (windowChanged) {
            sessionAutoCreationService.cancelSessionsForWindow(user, previousDayOfWeek,
                    previousStartTime, previousEndTime, previousTimezone);
        }

        // Auto-create sessions from this updated availability slot (for future dates)
        try {
            List<SkillSession> autoSessions = sessionAutoCreationService.createSessionsFromSlot(saved, user);
            LOG.info("Auto-created {} sessions from updated availability slot id={}",
                    autoSessions.size(), saved.getId());
        } catch (Exception e) {
            LOG.warn("Failed to auto-create sessions from updated slot id={}: {}", saved.getId(), e.getMessage());
        }

        return new ApiResponse<>("Availability slot updated", SlotResponse.fromEntity(saved));
    }

    @DeleteMapping("/my-slots/{id}")
    @Transactional
    public ApiResponse<Boolean> deleteSlot(@AuthenticationPrincipal User user, @PathVariable Long id) {
        UserAvailabilitySlot slot = slotRepository.findById(id)
                .orElseThrow(() -> new ResourceNotFoundException("Availability slot not found"));
        if (!slot.getUser().getId().equals(user.getId())) {
            throw new IllegalArgumentException("Cannot delete another user's slot");
        }
        // Withdrawing availability must withdraw the marketplace sessions it
        // generated — removing just the row left them public and bookable.
        sessionAutoCreationService.cancelSessionsForWindow(user, slot.getDayOfWeek(),
                slot.getStartTime(), slot.getEndTime(), slot.getTimezone());
        slotRepository.delete(slot);
        return new ApiResponse<>("Availability slot deleted", true);
    }

    @GetMapping("/mentor/{mentorId}/slots")
    public ApiResponse<List<SlotView>> mentorSlotsInTimezone(
            @PathVariable Long mentorId,
            @RequestParam(required = false) String timezone) {
        String targetTimezone = timezone == null || timezone.isBlank() ? ZoneId.systemDefault().getId() : timezone;
        ZoneId targetZone = ZoneId.of(targetTimezone);

        List<SlotView> slots = slotRepository.findByUserIdAndActiveTrue(mentorId).stream()
                .limit(MAX_SLOTS_PER_USER)
                .map(slot -> convertSlotToTargetTimezone(slot, targetZone))
                .sorted(Comparator.comparing(SlotView::dayOfWeek).thenComparing(SlotView::startTime))
                .toList();

        return new ApiResponse<>("Mentor slots fetched", slots);
    }

    @GetMapping("/overlap")
    public ApiResponse<List<SlotView>> overlap(
            @AuthenticationPrincipal User currentUser,
            @RequestParam Long mentorId,
            @RequestParam(required = false) String timezone) {
        String targetTimezone = timezone == null || timezone.isBlank() ? ZoneId.systemDefault().getId() : timezone;
        ZoneId targetZone = ZoneId.of(targetTimezone);

        List<SlotView> mentorSlots = slotRepository.findByUserIdAndActiveTrue(mentorId).stream()
                .limit(MAX_SLOTS_PER_USER)
                .map(slot -> convertSlotToTargetTimezone(slot, targetZone))
                .toList();

        List<SlotView> learnerSlots = slotRepository.findByUserIdAndActiveTrue(currentUser.getId()).stream()
                .limit(MAX_SLOTS_PER_USER)
                .map(slot -> convertSlotToTargetTimezone(slot, targetZone))
                .toList();

        if (learnerSlots.isEmpty()) {
            return new ApiResponse<>("Overlap slots fetched",
                    mentorSlots.stream().limit(MAX_SLOTS_RESPONSE).toList());
        }

        List<SlotView> overlapSlots = new ArrayList<>();
        for (SlotView mentor : mentorSlots) {
            for (SlotView learner : learnerSlots) {
                if (!mentor.dayOfWeek().equals(learner.dayOfWeek())) {
                    continue;
                }
                LocalTime start = max(LocalTime.parse(mentor.startTime(), TIME_FMT),
                        LocalTime.parse(learner.startTime(), TIME_FMT));
                LocalTime end = min(LocalTime.parse(mentor.endTime(), TIME_FMT),
                        LocalTime.parse(learner.endTime(), TIME_FMT));
                if (start.isBefore(end)) {
                    overlapSlots.add(new SlotView(
                            mentor.dayOfWeek(),
                            start.format(TIME_FMT),
                            end.format(TIME_FMT),
                            targetTimezone,
                            "Overlap slot"));
                }
            }
        }

        overlapSlots.sort(Comparator.comparing(SlotView::dayOfWeek).thenComparing(SlotView::startTime));
        return new ApiResponse<>("Overlap slots fetched",
                overlapSlots.stream().limit(MAX_SLOTS_RESPONSE).toList());
    }

    @GetMapping("/recommendations")
    public ApiResponse<List<RecommendedSlotView>> recommendedSlots(
            @AuthenticationPrincipal User currentUser,
            @RequestParam Long mentorId,
            @RequestParam(required = false) String timezone) {
        String targetTimezone = timezone == null || timezone.isBlank() ? ZoneId.systemDefault().getId() : timezone;
        ZoneId targetZone = ZoneId.of(targetTimezone);

        List<SlotView> overlapSlots = overlap(currentUser, mentorId, targetTimezone).data();
        if (overlapSlots.isEmpty()) {
            return new ApiResponse<>("Recommended slots fetched", List.of());
        }

        Map<Integer, Integer> dayPreference = new HashMap<>();
        Map<Integer, Integer> hourPreference = new HashMap<>();
        bookingRepository.findByLearnerIdOrderByCreatedAtDesc(currentUser.getId())
                .stream()
                .limit(30)
                .forEach(booking -> {
                    if (booking.getSession() == null || booking.getSession().getStartTime() == null) {
                        return;
                    }
                    ZonedDateTime preferred = booking.getSession().getStartTime().atZoneSameInstant(targetZone);
                    int day = preferred.getDayOfWeek().getValue();
                    int hour = preferred.getHour();
                    dayPreference.put(day, dayPreference.getOrDefault(day, 0) + 2);
                    hourPreference.put(hour, hourPreference.getOrDefault(hour, 0) + 1);
                });

        List<RecommendedSlotView> recommended = overlapSlots.stream()
                .map(slot -> {
                    int day = slot.dayOfWeek();
                    int hour = LocalTime.parse(slot.startTime(), TIME_FMT).getHour();
                    int historyScore = dayPreference.getOrDefault(day, 0) + hourPreference.getOrDefault(hour, 0);
                    String reason = historyScore > 0
                            ? "Matches your recent booking time preferences"
                            : "Best timezone overlap with mentor";
                    return new RecommendedSlotView(
                            slot.dayOfWeek(),
                            slot.startTime(),
                            slot.endTime(),
                            slot.timezone(),
                            historyScore,
                            reason);
                })
                .sorted(Comparator.comparingInt(RecommendedSlotView::historyScore).reversed()
                        .thenComparing(RecommendedSlotView::dayOfWeek)
                        .thenComparing(RecommendedSlotView::startTime))
                .limit(10)
                .toList();

        return new ApiResponse<>("Recommended slots fetched", recommended);
    }

    private static SlotView convertSlotToTargetTimezone(UserAvailabilitySlot slot, ZoneId targetZone) {
        ZoneId sourceZone = ZoneId.of(slot.getTimezone());
        DayOfWeek sourceDay = DayOfWeek.of(slot.getDayOfWeek());
        LocalDate sourceDate = LocalDate.now(sourceZone).with(TemporalAdjusters.nextOrSame(sourceDay));

        ZonedDateTime sourceStart = ZonedDateTime.of(sourceDate, LocalTime.parse(slot.getStartTime(), TIME_FMT),
                sourceZone);
        ZonedDateTime sourceEnd = ZonedDateTime.of(sourceDate, LocalTime.parse(slot.getEndTime(), TIME_FMT),
                sourceZone);
        ZonedDateTime targetStart = sourceStart.withZoneSameInstant(targetZone);
        ZonedDateTime targetEnd = sourceEnd.withZoneSameInstant(targetZone);

        return new SlotView(
                targetStart.getDayOfWeek().getValue(),
                targetStart.toLocalTime().format(TIME_FMT),
                targetEnd.toLocalTime().format(TIME_FMT),
                targetZone.getId(),
                "Converted from " + slot.getTimezone());
    }

    private static LocalTime max(LocalTime a, LocalTime b) {
        return a.isAfter(b) ? a : b;
    }

    private static LocalTime min(LocalTime a, LocalTime b) {
        return a.isBefore(b) ? a : b;
    }

    private static void validateSlotRequest(SlotRequest req) {
        if (req == null) {
            throw new IllegalArgumentException("Availability request is required");
        }
        if (req.dayOfWeek() == null || req.dayOfWeek() < 1 || req.dayOfWeek() > 7) {
            throw new IllegalArgumentException("dayOfWeek must be between 1 and 7");
        }
        if (req.startTime() == null || req.startTime().isBlank()) {
            throw new IllegalArgumentException("startTime is required");
        }
        if (req.endTime() == null || req.endTime().isBlank()) {
            throw new IllegalArgumentException("endTime is required");
        }
        if (req.timezone() == null || req.timezone().isBlank()) {
            throw new IllegalArgumentException("timezone is required");
        }

        try {
            LocalTime start = LocalTime.parse(req.startTime(), TIME_FMT);
            LocalTime end = LocalTime.parse(req.endTime(), TIME_FMT);
            if (!start.isBefore(end)) {
                throw new IllegalArgumentException("startTime must be before endTime");
            }
            ZoneId.of(req.timezone());
        } catch (DateTimeException ex) {
            throw new IllegalArgumentException(
                    "Invalid availability slot time or timezone. Use HH:mm times and a valid timezone identifier.");
        }
    }

/**
 * Immutable data carrier for slot request.
 */
    public record SlotRequest(Integer dayOfWeek, String startTime, String endTime, String timezone, Boolean active) {
    }

/**
 * Immutable data carrier for slot response.
 */
    public record SlotResponse(Long id, Integer dayOfWeek, String startTime, String endTime,
                               String timezone, boolean active) {
        static SlotResponse fromEntity(UserAvailabilitySlot slot) {
            return new SlotResponse(slot.getId(), slot.getDayOfWeek(), slot.getStartTime(),
                    slot.getEndTime(), slot.getTimezone(), slot.isActive());
        }
    }

/**
 * Immutable data carrier for slot view.
 */
    public record SlotView(Integer dayOfWeek, String startTime, String endTime, String timezone, String note) {
    }

/**
 * Immutable data carrier for recommended slot view.
 */
    public record RecommendedSlotView(
            Integer dayOfWeek,
            String startTime,
            String endTime,
            String timezone,
            Integer historyScore,
            String reason) {
    }
}
