package com.ticketrush.event;

import com.ticketrush.cache.CacheAsideService;
import com.ticketrush.cache.CacheKeyBuilder;
import com.ticketrush.event.dto.EventCreateRequest;
import com.ticketrush.event.dto.EventResponse;
import com.ticketrush.event.dto.EventUpdateRequest;
import com.ticketrush.exception.ResourceNotFoundException;
import com.ticketrush.user.User;
import com.ticketrush.user.UserRepository;
import io.micrometer.core.instrument.MeterRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageImpl;
import org.springframework.data.domain.Pageable;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.ObjectMapper;

import java.time.Duration;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.ThreadLocalRandom;

@Service
public class EventServiceImpl implements EventService {

    private static final Logger log = LoggerFactory.getLogger(EventServiceImpl.class);
    private static final String CACHE_NAME = "events";
    private static final Duration EVENTS_LIST_TTL = Duration.ofSeconds(45);
    private static final Duration EVENT_BASE_TTL = Duration.ofMinutes(5);
    private static final Duration NEGATIVE_CACHE_TTL = Duration.ofSeconds(10);

    private final EventRepository eventRepository;
    private final UserRepository userRepository;
    private final CacheAsideService cache;
    private final StringRedisTemplate redis;
    private final ObjectMapper mapper;
    private final MeterRegistry registry;

    @Value("${app.cache.enabled:true}")
    private boolean cacheEnabled = true;

    public EventServiceImpl(EventRepository eventRepository,
                            UserRepository userRepository,
                            CacheAsideService cache,
                            StringRedisTemplate redis,
                            ObjectMapper mapper,
                            MeterRegistry registry) {
        this.eventRepository = eventRepository;
        this.userRepository = userRepository;
        this.cache = cache;
        this.redis = redis;
        this.mapper = mapper;
        this.registry = registry;
    }

    @Override
    @Transactional
    public EventResponse createEvent(EventCreateRequest request) {
        User organizer = userRepository.findById(request.organizerId())
                .orElseThrow(() -> new ResourceNotFoundException("Organizer (User) not found with id: " + request.organizerId()));

        Event event = new Event();
        event.setOrganizer(organizer);
        event.setTitle(request.title());
        event.setDescription(request.description());
        event.setCategory(request.category());
        event.setStatus(com.ticketrush.event.EventStatus.DRAFT);
        event.setCreatedAt(OffsetDateTime.now());

        event = eventRepository.save(event);
        return mapToResponse(event);
    }

    @Override
    @Transactional(readOnly = true)
    public EventResponse getEventById(Long id) {
        if (!cacheEnabled) {
            return mapToResponse(findEventOrThrow(id));
        }

        String negativeKey = CacheKeyBuilder.eventNegativeKey(id);
        String eventKey = CacheKeyBuilder.eventIdKey(id);

        try {
            // Check negative cache first
            if (Boolean.TRUE.equals(redis.hasKey(negativeKey))) {
                registry.counter("ticketrush.cache.hits", "cache", "events_negative").increment();
                throw new ResourceNotFoundException("Event not found with id: " + id);
            }

            // Check positive cache
            String cached = redis.opsForValue().get(eventKey);
            if (cached != null) {
                registry.counter("ticketrush.cache.hits", "cache", "events").increment();
                return mapper.readValue(cached, EventResponse.class);
            }
        } catch (ResourceNotFoundException rnfe) {
            throw rnfe;
        } catch (Exception e) {
            log.warn("Cache read failed for event id={}, falling back to DB", id, e);
        }

        // Cache miss -> load from DB
        registry.counter("ticketrush.cache.misses", "cache", "events").increment();
        Optional<Event> eventOpt = eventRepository.findById(id);

        if (eventOpt.isEmpty()) {
            // Store negative cache with 10s TTL
            try {
                redis.opsForValue().set(negativeKey, "1", NEGATIVE_CACHE_TTL);
            } catch (Exception e) {
                log.warn("Failed to set negative cache for event id={}", id, e);
            }
            throw new ResourceNotFoundException("Event not found with id: " + id);
        }

        EventResponse response = mapToResponse(eventOpt.get());

        // Cache positive result with jittered TTL
        try {
            String json = mapper.writeValueAsString(response);
            redis.opsForValue().set(eventKey, json, jittered(EVENT_BASE_TTL));
        } catch (Exception e) {
            log.warn("Failed to write event id={} to cache", id, e);
        }

        return response;
    }

    @Override
    @Transactional(readOnly = true)
    public Page<EventResponse> getAllEvents(String category, Pageable pageable) {
        String cat = (category != null && !category.isBlank()) ? category : "-";

        if (!cacheEnabled) {
            Page<EventResponse> page;
            if (!"-".equals(cat)) {
                page = eventRepository.findByCategory(category, pageable).map(this::mapToResponse);
            } else {
                page = eventRepository.findAll(pageable).map(this::mapToResponse);
            }
            return page;
        }

        String cacheKey = CacheKeyBuilder.eventsListKey(category, pageable.getPageNumber(), pageable.getPageSize());

        List<EventResponse> content = cache.getOrLoad(CACHE_NAME, cacheKey, EVENTS_LIST_TTL,
                new TypeReference<List<EventResponse>>() {},
                () -> {
                    Page<EventResponse> page;
                    if (!"-".equals(cat)) {
                        page = eventRepository.findByCategory(category, pageable).map(this::mapToResponse);
                    } else {
                        page = eventRepository.findAll(pageable).map(this::mapToResponse);
                    }
                    return page.getContent();
                });

        return new PageImpl<>(content, pageable, content.size());
    }

    @Override
    @Transactional
    public EventResponse updateEvent(Long id, EventUpdateRequest request) {
        Event event = findEventOrThrow(id);

        if (request.title() != null) event.setTitle(request.title());
        if (request.description() != null) event.setDescription(request.description());
        if (request.category() != null) event.setCategory(request.category());
        if (request.status() != null) event.setStatus(request.status());

        event = eventRepository.save(event);

        evictEventCache(id);
        return mapToResponse(event);
    }

    @Override
    @Transactional
    public void deleteEvent(Long id) {
        Event event = findEventOrThrow(id);
        eventRepository.delete(event);
        evictEventCache(id);
    }

    private void evictEventCache(Long id) {
        try {
            redis.delete(CacheKeyBuilder.eventIdKey(id));
            redis.delete(CacheKeyBuilder.eventNegativeKey(id));
        } catch (Exception e) {
            log.warn("Failed to evict cache for event id={}", id, e);
        }
    }

    private Event findEventOrThrow(Long id) {
        return eventRepository.findById(id)
                .orElseThrow(() -> new ResourceNotFoundException("Event not found with id: " + id));
    }

    private EventResponse mapToResponse(Event event) {
        return new EventResponse(
                event.getId(),
                event.getOrganizer().getId(),
                event.getTitle(),
                event.getDescription(),
                event.getCategory(),
                event.getStatus(),
                event.getCreatedAt()
        );
    }

    private Duration jittered(Duration base) {
        long jitterBound = base.toMillis() / 5 + 1;
        return base.plusMillis(ThreadLocalRandom.current().nextLong(0, jitterBound));
    }
}
