package kr.siheung.taximate.trip.application;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.*;
import java.util.*;
import kr.siheung.taximate.common.error.*;
import kr.siheung.taximate.common.geo.LatLng;
import kr.siheung.taximate.common.lock.DistributedLock;
import kr.siheung.taximate.common.privacy.PrivacyProperties;
import kr.siheung.taximate.externalmobility.api.*;
import kr.siheung.taximate.identity.api.*;
import kr.siheung.taximate.trip.api.*;
import kr.siheung.taximate.trip.domain.*;
import kr.siheung.taximate.trip.web.*;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.context.event.EventListener;
import org.springframework.core.annotation.Order;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

@Service
public class TripService implements TripApi {
    private final TripRepository trips;
    private final RouteSnapshotRepository routes;
    private final IdentityApi identity;
    private final RoutePort provider;
    private final Clock clock;
    private final ObjectMapper mapper;
    private final RouteProperties routeProperties;
    private final PrivacyProperties privacy;
    private final ApplicationEventPublisher events;
    private final DistributedLock locks;
    private final TransactionTemplate tx;
    private final TripSpatialQuery spatial;
    /** Other modules' vetoes on a new trip (ride-room: a confirmed ride still in progress). */
    private final List<TripStartGuard> startGuards;
    public TripService(TripRepository trips, RouteSnapshotRepository routes, IdentityApi identity, RoutePort provider,
            Clock clock, ObjectMapper mapper, RouteProperties routeProperties, PrivacyProperties privacy,
            ApplicationEventPublisher events, DistributedLock locks, PlatformTransactionManager manager,
            TripSpatialQuery spatial, List<TripStartGuard> startGuards) {
        this.trips=trips; this.routes=routes; this.identity=identity; this.provider=provider; this.clock=clock;
        this.mapper=mapper; this.routeProperties=routeProperties; this.privacy=privacy; this.events=events;
        this.locks=locks; this.tx=new TransactionTemplate(manager); this.spatial=spatial; this.startGuards=List.copyOf(startGuards);
    }
    @Override public Set<UUID> findTripIdsWithOriginWithin(LatLng center, double radiusMeters) {
        return spatial.findIdsWithOriginWithin(center, radiusMeters);
    }
    public TripResponse create(UUID memberId, CreateTripRequest request) {
        return locks.withLock("trip-member:" + memberId, () -> {
            try {
                return tx.execute(s -> {
                    var now=now();
                    var consent=identity.requireLocationConsent(memberId);
                    if (request.desiredDepartureAt().isBefore(now.minusMinutes(5)) || request.desiredDepartureAt().isAfter(now.plusDays(7)))
                        throw new ApiException(ErrorCode.VALIDATION_FAILED, "Departure must be within now-5min and now+7days");
                    validatePoint(request.origin().location()); validatePoint(request.destination().location());
                    startGuards.forEach(g -> g.checkCanStart(memberId));
                    if (!trips.findByRequesterIdAndStatusIn(memberId, TripStatus.ACTIVE).isEmpty())
                        throw new ApiException(ErrorCode.ACTIVE_TRIP_EXISTS, "이미 활성 이동 요청이 있습니다");
                    TripIntent t=new TripIntent();
                    t.id=UUID.randomUUID(); t.requesterId=memberId; t.status=TripStatus.DRAFT;
                    t.setPlaces(request.origin(), request.destination()); t.desiredDepartureAt=request.desiredDepartureAt();
                    t.maxWaitMinutes=request.maxWaitMinutes(); t.maxDetourMinutes=request.maxDetourMinutes(); t.passengerCount=request.passengerCount();
                    t.locationConsentReference=consent; t.expiresAt=t.desiredDepartureAt.plusMinutes(t.maxWaitMinutes);
                    t.createdAt=now; t.updatedAt=now;
                    t=trips.saveAndFlush(t);
                    try { calculate(t); } catch (MobilityException e) { t.routeError=ErrorCode.ROUTE_UNAVAILABLE.name(); }
                    return response(t);
                });
            } catch (DataIntegrityViolationException e) {
                if (!trips.findByRequesterIdAndStatusIn(memberId, TripStatus.ACTIVE).isEmpty())
                    throw new ApiException(ErrorCode.ACTIVE_TRIP_EXISTS, "이미 활성 이동 요청이 있습니다");
                throw e;
            }
        });
    }
    @Transactional(readOnly=true)
    public TripResponse active(UUID memberId) {
        return trips.findByRequesterIdAndStatusIn(memberId, TripStatus.ACTIVE).stream().findFirst().map(this::response).orElse(null);
    }
    @Transactional(readOnly=true)
    public TripResponse ownedResponse(UUID id, UUID memberId) { return response(owned(id, memberId, false)); }
    @Transactional
    public TripResponse refresh(UUID id, UUID memberId) {
        TripIntent t=owned(id, memberId, true);
        if (!TripStatus.ACTIVE.contains(t.status) || !t.expiresAt.isAfter(now()))
            throw new ApiException(ErrorCode.TRIP_NOT_SEARCHABLE, "종료된 이동 요청입니다");
        identity.requireLocationConsent(memberId);
        try { calculate(t); }
        catch (MobilityException e) {
            var existing=route(t);
            if (existing == null || !existing.expiresAt().isAfter(now()))
                throw new ApiException(ErrorCode.ROUTE_UNAVAILABLE, "경로를 불러올 수 없습니다", Map.of("reason", e.reason().name()));
        }
        return response(t);
    }
    @Transactional
    public TripResponse cancel(UUID id, UUID memberId) {
        TripIntent t=owned(id, memberId, true); cancelActive(t); return response(t);
    }
    private void calculate(TripIntent t) { calculate(t, null); }
    /** Car route from {@code start} (null = the trip origin) to the trip destination; becomes the trip's route snapshot. */
    private void calculate(TripIntent t, LatLng start) {
        LatLng from=start==null?t.origin().location():start;
        var result=provider.findCarRoute(from, t.destination().location());
        if (result.path() == null || result.path().size() < 2 || result.distanceMeters() < 0 || result.durationSeconds() < 0)
            throw new MobilityException(MobilityException.Reason.NO_ROUTE);
        RouteSnapshot r=new RouteSnapshot(); r.id=UUID.randomUUID(); r.tripIntentId=t.id;
        r.provider=result.provider(); r.originLat=from.lat(); r.originLng=from.lng();
        r.destinationLat=t.destinationLat; r.destinationLng=t.destinationLng;
        try { r.pathJson=mapper.writeValueAsString(result.path()); }
        catch (JsonProcessingException e) { throw new IllegalStateException("Cannot serialize route", e); }
        r.distanceMeters=result.distanceMeters(); r.durationSeconds=result.durationSeconds();
        r.taxiFareWon=result.taxiFareWon();
        r.providerRequestId=result.providerRequestId(); r.calculatedAt=now();
        r.expiresAt=r.calculatedAt.plusMinutes(routeProperties.snapshotTtlMinutes());
        routes.saveAndFlush(r); t.routeSnapshotId=r.id; t.routeError=null; t.status=TripStatus.SEARCHING; t.updatedAt=now();
    }
    @Override @Transactional
    public void updateDestination(UUID tripId, UUID memberId, kr.siheung.taximate.common.place.PlaceRef destination, LatLng start) {
        TripIntent t=owned(tripId, memberId, true);
        if (!TripStatus.SEARCHABLE.contains(t.status) || !t.expiresAt.isAfter(now()))
            throw new ApiException(ErrorCode.TRIP_NOT_SEARCHABLE, "종료된 이동 요청입니다");
        identity.requireLocationConsent(memberId);
        validatePoint(destination.location());
        t.setPlaces(t.origin(), destination);
        try { calculate(t, start); }
        catch (MobilityException e) {
            throw new ApiException(ErrorCode.ROUTE_UNAVAILABLE, "경로를 불러올 수 없습니다", Map.of("reason", e.reason().name()));
        }
    }
    @Override @Transactional
    public boolean rerouteFrom(UUID tripId, UUID memberId, LatLng start) {
        TripIntent t=owned(tripId, memberId, true);
        if (!TripStatus.SEARCHABLE.contains(t.status) || t.destination()==null || start==null) return false;
        TripStatus status=t.status;
        try { calculate(t, start); }
        catch (RuntimeException e) { return false; } // provider down / no route: keep the previous route
        t.status=status; // a new route does not change where the trip is in its lifecycle
        return true;
    }
    @Override @Transactional(readOnly=true)
    public TripIntentView getTrip(UUID tripId) { return view(required(tripId, false)); }
    @Override @Transactional
    public TripIntentView updatePassengerCount(UUID tripId, UUID memberId, int passengerCount) {
        if (passengerCount < 1 || passengerCount > 3)
            throw new ApiException(ErrorCode.VALIDATION_FAILED, "본인을 포함해 1~3명을 선택해 주세요");
        TripIntent t=owned(tripId, memberId, true);
        if (!TripStatus.SEARCHABLE.contains(t.status) || !t.expiresAt.isAfter(now()))
            throw new ApiException(ErrorCode.TRIP_NOT_SEARCHABLE, "종료된 이동 요청입니다");
        identity.requireLocationConsent(memberId);
        t.passengerCount=passengerCount; t.updatedAt=now();
        return view(t);
    }
    @Override @Transactional(readOnly=true)
    public TripIntentView getOwnedTrip(UUID tripId, UUID memberId) { return view(owned(tripId, memberId, false)); }
    @Override @Transactional(readOnly=true)
    public List<TripIntentView> getTrips(Collection<UUID> ids) { return trips.findAllById(ids).stream().map(this::view).toList(); }
    @Override @Transactional
    public void extendExpiryForRoom(Collection<UUID> ids, OffsetDateTime departureWindowEnd) {
        ids.stream().distinct().sorted().forEach(id -> {
            TripIntent t=required(id, true);
            var minimum=departureWindowEnd.plusMinutes(t.maxWaitMinutes);
            if (TripStatus.ACTIVE.contains(t.status) && t.expiresAt.isBefore(minimum)) {
                t.expiresAt=minimum; t.updatedAt=now();
            }
        });
    }
    @Override @Transactional
    public void markMatched(Collection<UUID> ids) {
        ids.stream().distinct().sorted().forEach(id -> {
            TripIntent t=required(id, true);
            if (TripStatus.ACTIVE.contains(t.status)) t.end(TripStatus.MATCHED, now());
        });
    }
    @Override @Transactional
    public void eraseEndedLocations(Collection<UUID> ids) {
        ids.stream().distinct().sorted().forEach(id -> trips.lockById(id).ifPresent(t -> {
            if (!TripStatus.ACTIVE.contains(t.status)) erase(t);
        }));
    }
    @Override @Transactional
    public void releaseToSearching(UUID id) {
        TripIntent t=required(id, true);
        if (t.status == TripStatus.NO_MATCH) { t.status=TripStatus.SEARCHING; t.updatedAt=now(); }
    }
    @Override @Transactional(readOnly=true)
    public TripStats statsSince(OffsetDateTime since) {
        Map<TripStatus,Long> counts=new EnumMap<>(TripStatus.class);
        for (Object[] row : trips.countsSince(since)) counts.put((TripStatus)row[0], ((Number)row[1]).longValue());
        return new TripStats(counts.values().stream().mapToLong(Long::longValue).sum(), counts.getOrDefault(TripStatus.MATCHED,0L),
                counts.getOrDefault(TripStatus.NO_MATCH,0L), counts.getOrDefault(TripStatus.EXPIRED,0L), counts.getOrDefault(TripStatus.CANCELLED,0L));
    }
    @EventListener @Transactional
    public void consentWithdrawn(LocationConsentWithdrawnEvent event) {
        trips.findActiveIds(event.memberId(), TripStatus.ACTIVE).stream()
                .forEach(id -> { TripIntent t=required(id,true); t.locationConsentReference=null; cancelActive(t); });
    }
    /** 회원 탈퇴: cancel the active trip (rooms react to TripCancelledEvent), then destroy every trip's location. */
    @EventListener @Order(10) @Transactional
    public void memberWithdrawn(MemberWithdrawnEvent event) {
        for (UUID id : trips.findIdsByRequester(event.memberId())) {
            TripIntent t=required(id,true); cancelActive(t); t.locationConsentReference=null; erase(t);
        }
    }
    /**
     * Destroys precise location data of a trip whose purpose has ended: coordinates, place names, addresses and
     * provider ids of origin/destination, and the stored route path. Kind, distance, duration and fare remain.
     */
    private void erase(TripIntent t) {
        if (t.originLat != null || t.destinationLat != null || t.originName != null || t.destinationName != null
                || t.originAddress != null || t.destinationAddress != null) {
            t.purgeLocation(); t.updatedAt=now();
        }
        routes.purgeForTrip(t.id);
    }
    private void cancelActive(TripIntent t) {
        if (TripStatus.ACTIVE.contains(t.status)) {
            t.end(TripStatus.CANCELLED, now()); events.publishEvent(new TripCancelledEvent(t.id, t.requesterId));
            // Room listeners (cancel / leave) ran synchronously above; the trip's purpose is over.
            erase(t);
        }
    }
    @Scheduled(fixedDelay=60000) @Transactional
    public void expire() { var now=now(); trips.lockExpired(TripStatus.ACTIVE, now).forEach(t -> { t.end(TripStatus.EXPIRED, now); erase(t); }); }
    /** MATCHED trips whose room was never closed are swept this long after their own window (safety net). */
    private static final int MATCHED_SWEEP_HOURS=24;
    /** Safety net for the immediate erasure (rows ended before this rule existed, missed hooks). */
    @Scheduled(fixedDelay=600000) @Transactional
    public void purgeLocations() {
        var now=now();
        for (TripIntent t : trips.lockForPurge(now.minusHours(privacy.locationRetentionHours()), TripStatus.MATCHED,
                now.minusHours(Math.max(privacy.locationRetentionHours(), MATCHED_SWEEP_HOURS)))) erase(t);
    }
    private TripIntent required(UUID id, boolean lock) {
        return (lock ? trips.lockById(id) : trips.findById(id)).orElseThrow(() -> ApiException.notFound("Trip"));
    }
    private TripIntent owned(UUID id, UUID memberId, boolean lock) {
        var t=required(id,lock); if (!t.requesterId.equals(memberId)) throw ApiException.forbidden("본인의 이동 요청만 조회할 수 있습니다"); return t;
    }
    private RouteView route(TripIntent t) {
        if (t.routeSnapshotId == null) return null;
        return routes.findById(t.routeSnapshotId).map(r -> {
            try { return new RouteView(r.id,r.provider,r.distanceMeters,r.durationSeconds,
                    mapper.readValue(r.pathJson,new TypeReference<List<LatLng>>(){}),r.taxiFareWon,r.calculatedAt,r.expiresAt); }
            catch (JsonProcessingException e) { throw new IllegalStateException("Invalid stored route",e); }
        }).orElse(null);
    }
    private TripIntentView view(TripIntent t) {
        return new TripIntentView(t.id,t.requesterId,t.status,t.origin(),t.destination(),t.desiredDepartureAt,
                t.maxWaitMinutes,t.maxDetourMinutes,t.passengerCount,route(t),t.expiresAt);
    }
    private TripResponse response(TripIntent t) {
        return new TripResponse(t.id,t.status,t.origin(),t.destination(),t.desiredDepartureAt,t.maxWaitMinutes,t.maxDetourMinutes,
                t.passengerCount,TripResponse.RouteResponse.from(route(t)),t.routeError,t.expiresAt,t.createdAt);
    }
    private OffsetDateTime now() { return OffsetDateTime.now(clock); }
    private static void validatePoint(LatLng p) {
        if (!Double.isFinite(p.lat()) || !Double.isFinite(p.lng())) throw new ApiException(ErrorCode.VALIDATION_FAILED,"Invalid coordinates");
    }
}
