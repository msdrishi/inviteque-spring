package com.invitique.service.impl;

import com.invitique.domain.model.*;
import com.invitique.domain.repository.*;
import com.invitique.dto.rsvp.RsvpSummaryResponse;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.*;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

/** Guests' answers must stay on the event they were given for when the couple edits the schedule. */
class RsvpEventSyncTest {

    private final List<WeddingEvent> events = new ArrayList<>();
    private final List<RsvpEventResponse> replies = new ArrayList<>();
    private final Set<UUID> groupLinked = new HashSet<>();

    private final InviteRepository inviteRepository = mock(InviteRepository.class);
    private final RsvpRepository rsvpRepository = mock(RsvpRepository.class);
    private Invite invite;
    private Rsvp guest;
    private RsvpServiceImpl service;

    @BeforeEach
    void setUp() {
        invite = Invite.builder().id(UUID.randomUUID()).code("TEST").build();
        guest = Rsvp.builder().id(UUID.randomUUID()).wedding(invite).guestName("Guest").build();

        WeddingEventRepository eventRepository = mock(WeddingEventRepository.class);
        when(eventRepository.findByWeddingOrderBySortOrderAscCreatedAtAsc(any())).thenAnswer(i -> events.stream()
                .sorted(Comparator.comparing(WeddingEvent::getSortOrder)).collect(Collectors.toList()));
        when(eventRepository.save(any())).thenAnswer(i -> {
            WeddingEvent ev = i.getArgument(0);
            if (ev.getId() == null) {
                ev.setId(UUID.randomUUID());
                events.add(ev);
            }
            return ev;
        });
        doAnswer(i -> events.remove((WeddingEvent) i.getArgument(0))).when(eventRepository).delete(any());

        RsvpEventResponseRepository replyRepository = mock(RsvpEventResponseRepository.class);
        when(replyRepository.existsByEventId(any())).thenAnswer(i -> replies.stream()
                .anyMatch(r -> r.getEvent().getId().equals(i.getArgument(0))));
        when(replyRepository.countAttendingByEventId(any())).thenAnswer(i -> replies.stream()
                .filter(r -> r.getEvent().getId().equals(i.getArgument(0)) && "yes".equals(r.getResponse())).count());
        when(replyRepository.findByRsvpIds(any())).thenReturn(replies);

        GuestGroupEventRepository groupEventRepository = mock(GuestGroupEventRepository.class);
        when(groupEventRepository.existsByEventId(any())).thenAnswer(i -> groupLinked.contains((UUID) i.getArgument(0)));

        when(inviteRepository.findByCode("TEST")).thenReturn(Optional.of(invite));
        when(rsvpRepository.findByWeddingOrderBySubmittedAtDesc(invite)).thenReturn(List.of(guest));

        service = new RsvpServiceImpl(inviteRepository, eventRepository, mock(GuestGroupRepository.class),
                groupEventRepository, mock(InvitationLinkRepository.class), rsvpRepository, replyRepository);

        schedule("Arrival", "Holy Matrimony", "Toast & Lunch", "Send-off");
        reply("Holy Matrimony", "yes");
        reply("Toast & Lunch", "yes");
    }

    @Test
    void deletingAnEventDoesNotMoveItsRepliesToTheNextOne() {
        schedule("Arrival", "Holy Matrimony", "Send-off");

        assertThat(activeNames()).containsExactly("Arrival", "Holy Matrimony", "Send-off");
        assertThat(repliedTo()).containsExactly("Holy Matrimony", "Toast & Lunch");
        assertThat(event("Toast & Lunch").getIsActive()).isFalse();

        Map<String, Long> counts = service.getPublicRsvpSummary("TEST").getEventCounts().stream().collect(Collectors.toMap(
                RsvpSummaryResponse.EventCountDto::getEventName, RsvpSummaryResponse.EventCountDto::getAttending));
        assertThat(counts).isEqualTo(Map.of("Arrival", 0L, "Holy Matrimony", 1L, "Send-off", 0L));
        assertThat(service.getPublicExportRsvpsCsv("TEST")).contains("\"Holy Matrimony; Toast & Lunch (removed)\"");
    }

    @Test
    void deletedEventWithoutRepliesIsRemoved() {
        schedule("Holy Matrimony", "Toast & Lunch", "Send-off");

        assertThat(events).extracting(WeddingEvent::getName).doesNotContain("Arrival");
        assertThat(repliedTo()).containsExactly("Holy Matrimony", "Toast & Lunch");
    }

    @Test
    void deletedEventWithOnlyADeclineIsKeptInactive() {
        reply("Send-off", "no");
        schedule("Arrival", "Holy Matrimony", "Toast & Lunch");

        assertThat(event("Send-off").getIsActive()).isFalse();
    }

    @Test
    void deletedEventThatAGuestGroupIsLimitedToIsKeptInactive() {
        groupLinked.add(event("Send-off").getId());
        schedule("Arrival", "Holy Matrimony", "Toast & Lunch");

        assertThat(event("Send-off").getIsActive()).isFalse();
    }

    @Test
    void reAddingADeletedEventRestoresItsReplies() {
        WeddingEvent toast = event("Toast & Lunch");
        schedule("Arrival", "Holy Matrimony", "Send-off");
        schedule("Arrival", "Holy Matrimony", "Send-off", "Toast & Lunch");

        assertThat(event("Toast & Lunch")).isSameAs(toast);
        assertThat(toast.getIsActive()).isTrue();
        assertThat(events).hasSize(4);
    }

    @Test
    void reorderingKeepsReplies() {
        schedule("Send-off", "Toast & Lunch", "Arrival", "Holy Matrimony");

        assertThat(activeNames()).containsExactly("Send-off", "Toast & Lunch", "Arrival", "Holy Matrimony");
        assertThat(repliedTo()).containsExactly("Holy Matrimony", "Toast & Lunch");
        assertThat(events).hasSize(4);
    }

    @Test
    void renamingInPlaceKeepsReplies() {
        schedule("Arrival", "Holy Matrimony", "Wedding Feast", "Send-off");

        assertThat(repliedTo()).containsExactly("Holy Matrimony", "Wedding Feast");
        assertThat(events).hasSize(4);
    }

    @Test
    void caseAndSpacingChangesAreNotANewEvent() {
        schedule("Send-off", "  TOAST & lunch ", "Holy Matrimony");

        assertThat(repliedTo()).containsExactly("Holy Matrimony", "TOAST & lunch");
    }

    @Test
    void addingInTheMiddleKeepsReplies() {
        schedule("Arrival", "Family Photos", "Holy Matrimony", "Toast & Lunch", "Send-off");

        assertThat(activeNames()).containsExactly("Arrival", "Family Photos", "Holy Matrimony", "Toast & Lunch", "Send-off");
        assertThat(repliedTo()).containsExactly("Holy Matrimony", "Toast & Lunch");
    }

    @Test
    void replacingAnEventElsewhereInTheListIsNotARename() {
        schedule("Arrival", "Holy Matrimony", "Send-off", "After Party");

        assertThat(activeNames()).containsExactly("Arrival", "Holy Matrimony", "Send-off", "After Party");
        assertThat(repliedTo()).containsExactly("Holy Matrimony", "Toast & Lunch");
        assertThat(event("Toast & Lunch").getIsActive()).isFalse();
    }

    @Test
    void blankTitleWhileEditingKeepsTheEvent() {
        schedule("Arrival", "Holy Matrimony", "", "Send-off");
        assertThat(activeNames()).containsExactly("Arrival", "Holy Matrimony", "Toast & Lunch", "Send-off");

        schedule("Arrival", "Holy Matrimony", "Wedding Feast", "Send-off");
        assertThat(repliedTo()).containsExactly("Holy Matrimony", "Wedding Feast");
    }

    @Test
    void sameNamedEventsAreToldApartByDate() {
        scheduleItems(item("Reception", "1 May"), item("Reception", "8 May"));
        WeddingEvent second = events.stream().filter(e -> "8 May".equals(e.getEventDate())).findFirst().orElseThrow();
        replies.clear();
        replies.add(RsvpEventResponse.builder().rsvp(guest).event(second).response("yes").build());

        scheduleItems(item("Reception", "8 May"));

        assertThat(second.getIsActive()).isTrue();
        assertThat(second.getEventDate()).isEqualTo("8 May");
    }

    private void schedule(String... titles) {
        scheduleItems(Arrays.stream(titles).map(t -> item(t, null)).toArray(Map[]::new));
    }

    private void scheduleItems(Map<?, ?>... items) {
        invite.setScheduleData(new HashMap<>(Map.of("items", List.of(items))));
        service.syncEventsFromScheduleData(invite);
    }

    private Map<String, Object> item(String title, String date) {
        Map<String, Object> item = new HashMap<>();
        item.put("title", title);
        item.put("date", date);
        return item;
    }

    private void reply(String eventName, String response) {
        replies.add(RsvpEventResponse.builder().rsvp(guest).event(event(eventName)).response(response).build());
    }

    private WeddingEvent event(String name) {
        return events.stream().filter(e -> e.getName().equals(name)).findFirst().orElseThrow();
    }

    private List<String> activeNames() {
        return events.stream().filter(WeddingEvent::getIsActive)
                .sorted(Comparator.comparing(WeddingEvent::getSortOrder))
                .map(WeddingEvent::getName).collect(Collectors.toList());
    }

    private List<String> repliedTo() {
        return replies.stream().map(r -> r.getEvent().getName()).collect(Collectors.toList());
    }
}
