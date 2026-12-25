package org.agentmailbox.app.core;

import java.time.Instant;
import java.util.*;
import static java.nio.charset.StandardCharsets.UTF_8;
import static org.agentmailbox.app.core.Json.*;
import static org.agentmailbox.app.core.JobState.*;
import static org.agentmailbox.app.core.Budget.*;

/** One immutable record per print intent. Rebuild derived state by replay, never by resending. */
public record Job(Envelope envelope, JobState state, Set<Source> sources, Raster.Ref approved,
                  boolean auto, List<Change> history) {
    public enum Source { LOCAL, MANUAL, TUNNEL }
    public record Change(Instant at, String action, Raster.Ref raster, boolean automatic) {}
    static final int MAX_RECORD_BYTES = 1024 * 1024;

    public Job {
        sources = Collections.unmodifiableSet(EnumSet.copyOf(sources));
        history = Collections.unmodifiableList(new ArrayList<>(history));
    }
    public String owner() { return sources.contains(Source.TUNNEL) ? envelope.claimedAgent : null; }
    public String id() { return envelope.id; }
    public Instant received() { return history.get(0).at; }

    static Job first(Envelope e, Source source, Instant at) {
        check(source != Source.TUNNEL || e.claimedAgent != null);
        return new Job(e, source == Source.LOCAL ? DRAFT : RECEIVED, EnumSet.of(source), null, false,
                Collections.singletonList(new Change(at, source.name(), null, false)));
    }

    public record Observation(Instant at,String note) {}
    public Observation observation() {
        for(Change c:history) {
            if(c.action.equals("PAPER")) return new Observation(c.at,"");
            if(c.action.startsWith("SEEN_"))
                return new Observation(c.at,new String(Base64.getUrlDecoder().decode(c.action.substring(5)),UTF_8));
        }
        return null;
    }
    Job seen(String note,Instant at) {
        if(state!=DEVICE_ACCEPTED && state!=UNCERTAIN) throw new IllegalStateException("ILLEGAL_TRANSITION");
        check(Envelope.chars(note)<=120 && note.codePoints().noneMatch(Character::isISOControl));
        String action="SEEN_"+Base64.getUrlEncoder().withoutPadding().encodeToString(note.getBytes(UTF_8));
        return new Job(envelope,state,sources,approved,auto,append(new Change(at,action,null,false)));
    }
    public boolean acknowledged() { return history.stream().anyMatch(c->"ACK".equals(c.action)); }
    public String stage() {
        return switch(state) {
            case READY_TO_PRINT, WAITING_FOR_PRINTER -> "APPROVED";
            case DEVICE_ACCEPTED,PRINT_CONFIRMED -> acknowledged() ? "COMPLETION_UNVERIFIED" : "UNCERTAIN";
            default -> state.name();
        };
    }
    public Map<String,Object> receipt() {
        Map<String,Object> data=new TreeMap<>();
        data.put("job_id",id());data.put("state",state.name());data.put("stage",stage());
        data.put("device_ack",acknowledged());
        data.put("operator_seen",observation()!=null);
        if(observation()!=null) data.put("seen_at",observation().at().toString());
        if(approved!=null) data.put("approval",approvedBy());
        return data;
    }
    public String approvedBy() {
        for(int i=history.size()-1;i>=0;i--) {
            Change c=history.get(i);
            if(c.raster!=null) return c.action.equals("APPROVE_DIRECT") ? "direct" : c.automatic ? "legacy_auto" : "local";
        }
        return "none";
    }
    Job pin(String action,Instant at) {
        check(state==RECEIVED && owner()!=null && action.matches("PIN_[0-9a-f]{64}"));
        return new Job(envelope,state,sources,approved,auto,append(new Change(at,action,null,false)));
    }

    Job merge(Source source, Instant at) {
        if (sources.contains(source)) return this;
        check(source != Source.LOCAL && !sources.contains(Source.LOCAL));
        check(source != Source.TUNNEL || envelope.claimedAgent != null);
        Set<Source> merged = EnumSet.copyOf(sources);
        merged.add(source);
        return new Job(envelope, state, merged, approved, auto, append(new Change(at, source.name(), null, false)));
    }

    private List<Change> append(Change c) {
        List<Change> changes = new ArrayList<>(history);
        changes.add(c);
        return changes;
    }

    Job step(Event event, Instant now) { return step(event, now, null, false); }
    Job step(Event event, Instant now, Raster.Ref raster, boolean automatic) {
        JobState next = state.next(event);
        boolean approval = event == Event.APPROVE_OFFLINE || event == Event.APPROVE_ONLINE || event == Event.APPROVE_DIRECT;
        check(approval == (raster != null));
        check(!automatic || (approval && owner() != null));
        if (event == Event.DROP_AUTO) check(auto);
        boolean clear = next == AWAITING_CONFIRMATION || next == OVER_BUDGET;
        return new Job(envelope, next, sources, clear ? null : approval ? raster : approved,
                !clear && event != Event.DROP_AUTO && (approval ? automatic : auto), append(new Change(now, event.name(), raster, automatic)));
    }

    byte[] encodeRecord() {
        List<Object> events = new ArrayList<>();
        for (Change change : history) {
            List<Object> row = new ArrayList<>();
            row.add(change.at.toString());
            row.add(change.action);
            if (change.raster != null) {
                Raster.Ref r = change.raster;
                row.add(r.profile().widthDots());
                row.add(r.profile().dpi());
                row.add(r.profile().revision());
                row.add(r.rows());
                row.add(r.snapshotHash());
                row.add(change.automatic ? 1 : 0);
            }
            events.add(row);
        }
        Map<String, Object> data = new TreeMap<>();
        data.put("version", 1);
        data.put("envelope", read(envelope.bytes()));
        data.put("events", events);
        data.put("checksum", digest(encode(data)));
        byte[] bytes = encode(data).getBytes(UTF_8);
        // Reserve room for in-flight outcomes. Never discard old IDs to make space.
        String last = history.get(history.size() - 1).action();
        boolean safetyEvent = last.equals(Event.DROP_AUTO.name()) || last.equals(Event.DISCONNECT.name())
                || last.equals(Event.INVALIDATE.name());
        boolean reserve = state.pending() && !safetyEvent;
        if (bytes.length > MAX_RECORD_BYTES || (reserve && bytes.length > MAX_RECORD_BYTES - 4096))
            throw new IllegalStateException("RECORD_FULL");
        return bytes;
    }

    static Job restore(String id, byte[] bytes) {
        check(bytes.length <= MAX_RECORD_BYTES);
        Map<String, Object> data = read(bytes);
        String checksum = str(data.remove("checksum"));
        check(checksum.equals(digest(encode(data))) && number(data.get("version")) == 1);
        Envelope e = Envelope.parse(encode(data.get("envelope")).getBytes(UTF_8));
        check(e.id.equals(id));
        Job job = null;
        // Keep only the last event in the replay cursor, avoiding quadratic history copies.
        List<Change> events = new ArrayList<>();
        for (Object item : array(data.get("events"))) {
            List<?> row = array(item);
            check(row.size() == 2 || row.size() == 8);
            Instant time = Instant.parse(str(row.get(0)));
            String action = str(row.get(1));
            if (job == null) job = first(e, Source.valueOf(action), time);
            else if (action.startsWith("SEEN_")) job=job.seen(new String(Base64.getUrlDecoder().decode(action.substring(5)),UTF_8),time);
            else if (action.startsWith("PIN_")) job=job.pin(action,time);
            else if (action.equals("TUNNEL") || action.equals("MANUAL"))
                job = job.merge(Source.valueOf(action), time);
            else {
                Raster.Ref raster = row.size() == 2 ? null : new Raster.Ref(
                        new Profile(number(row.get(2)), number(row.get(3)), str(row.get(4))),
                        number(row.get(5)), str(row.get(6)));
                job = job.step(Event.valueOf(action), time, raster, raster != null && number(row.get(7)) == 1);
            }
            check(job.history.size() == 1);
            events.add(job.history.get(0));
            job = new Job(e, job.state, job.sources, job.approved, job.auto, Collections.emptyList());
        }
        check(job != null);
        job = new Job(e, job.state, job.sources, job.approved, job.auto, events);
        check(Arrays.equals(bytes, job.encodeRecord()));
        return job;
    }
}
