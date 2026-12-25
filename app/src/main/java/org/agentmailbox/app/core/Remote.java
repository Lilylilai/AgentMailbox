package org.agentmailbox.app.core;

import java.io.IOException;
import java.util.Arrays;
import java.util.Map;
import java.util.Objects;
import java.util.TreeMap;
import static java.nio.charset.StandardCharsets.UTF_8;
import org.agentmailbox.app.core.Access.Agent;
import org.agentmailbox.app.core.Access.Principal;
import org.agentmailbox.app.core.Access.Right;

/** Only this surface is to be bound by the transport. No local admin, storage or printer methods. */
public final class Remote {
    public static final String JSON = "application/json", PNG = "image/png";
    public static final int MAX_CREDENTIAL = 512, MAX_JSON = 256;

    public enum Operation {
        SUBMIT(Envelope.MAX_BYTES, MAX_JSON), STATUS(128, MAX_JSON), PREVIEW(256, PreviewPng.MAX_BYTES),
        PROFILE(32, MAX_JSON);

        public final int requestLimit, responseLimit;
        Operation(int request, int response) { requestLimit = request; responseLimit = response; }
    }

    /** Injected by the trusted host. Resolve each call against current revocation state. */
    interface Authenticator {
        Principal authenticate(byte[] credential) throws IOException;
    }

    /** Reserved for a future transport. No issuer, routing or URL mode in v1. */
    public interface PreviewLinkIssuer {
        String issueOnce(Agent viewer, Mailbox.Key key, String snapshotHash, java.time.Instant expiresAt);
    }

    public static final class Request {
        private final Operation operation;
        private final String type;
        private final byte[] body;
        private final boolean oversized;

        public Request(Operation operation, String type, byte[] body) {
            this.operation = operation;
            this.type = type;
            oversized = operation != null && body != null && body.length > operation.requestLimit;
            this.body = oversized || body == null || operation == null ? null : body.clone();
        }
    }

    private record Pin(Agent agent, String credentialId, Mailbox.Key key, String hash, Job job) {}

    public static final class Response {
        private final Pin pin;
        private final String mime;
        private final byte[] bytes;
        private final String error;
        private Response(String mime, byte[] bytes, String error) {
            this(mime, bytes, error, null);
        }
        private Response(String mime, byte[] bytes, String error, Pin pin) {
            this.pin = pin;
            this.mime = mime;
            this.bytes = bytes;
            this.error = error;
        }
        Job plate() { return pin == null ? null : pin.job(); }
        public String mime() { return mime; }
        public int length() { return bytes.length; }
        public byte[] body() { return bytes.clone(); }
        public String error() { return error; }
    }

    public record Thumbnail(byte[] packed,String revision,String hash) {}
    public record Prepared(byte[] data,boolean directCandidate,Runnable committed) {
        public Prepared(byte[] data,Runnable committed) { this(data,false,committed); }
    }
    public interface LocalShares {
        default Prepared prepare(Principal subject,Envelope envelope,boolean oauth) throws IOException { return null; }
        default int logicalRows(Job job,Prepared prepared) { return 0; }
        default byte[] catalog(String kind) throws IOException { throw new IOException(); }
        default Thumbnail thumbnail(String id,int size) throws IOException { return null; }
        default Map<String,Object> geometry(String agent) { return Map.of(); }
        default Raster physical(String snapshot) throws IOException { throw new IOException(); }
        boolean mayRead(String agentId, String snapshotId);
        // Existing owner snapshots were approved on the phone before per-image opt-out.
        default boolean ownerAllowed(String snapshotId) { return true; }
    }
    private final LocalShares shares;
    boolean local() { return shares != null; }

    private final Mailbox mailbox;
    private final Authenticator principal;
    private final int previewLimit;

    public Remote(Mailbox mailbox) { this(mailbox, mailbox::authenticate); }

    public Remote(Mailbox mailbox, int previewLimit) { this(mailbox, mailbox::authenticate, previewLimit); }

    Remote(Mailbox mailbox, Authenticator principal) {
        this(mailbox, principal, Operation.PREVIEW.responseLimit);
    }

    /** Host can impose a smaller binary limit. JSON receipts always fit the fixed bound. */
    Remote(Mailbox mailbox, Authenticator principal, int previewLimit) {
        this(mailbox,principal,previewLimit,null,Mailbox.Submission.REMOTE);
    }

    Remote(Mailbox mailbox, LocalShares shares, int previewLimit) {
        this(mailbox, mailbox::authenticate, previewLimit, Objects.requireNonNull(shares), Mailbox.Submission.LOCAL);
    }

    static Remote publicBearer(Mailbox mailbox, Authenticator principal, LocalShares shares) {
        return new Remote(mailbox, principal, Loopback.MAX_PNG, Objects.requireNonNull(shares), Mailbox.Submission.PUBLIC_BEARER);
    }

    static Remote oauth(Mailbox mailbox, Authenticator principal, int previewLimit, LocalShares shares) {
        return new Remote(mailbox, principal, previewLimit, Objects.requireNonNull(shares), Mailbox.Submission.OAUTH);
    }

    private final Mailbox.Submission submission;
    private Remote(Mailbox mailbox, Authenticator principal, int previewLimit, LocalShares shares, Mailbox.Submission submission) {
        this.submission = submission;
        this.shares = shares;
        this.mailbox = Objects.requireNonNull(mailbox);
        this.principal = Objects.requireNonNull(principal);
        if (previewLimit < MAX_JSON || previewLimit > Operation.PREVIEW.responseLimit)
            throw new IllegalArgumentException("INVALID_LIMIT");
        this.previewLimit = previewLimit;
    }

    private Principal authenticate(byte[] credential) throws IOException {
        byte[] copy = credential.clone();
        try {
            Principal subject = principal.authenticate(copy);
            return subject != null && subject.active(mailbox.now()) ? subject : null;
        } catch (RuntimeException failure) {
            return null;
        } finally {
            Arrays.fill(copy, (byte) 0);
        }
    }

    // Never hold the journal lock during WebView work. Recheck the winner under
    // that lock: a concurrent enqueue can have a different server timestamp.
    Response letter(byte[] token,Letter letter) {
        try {
            Principal p;
            Envelope e;
            boolean render;
            synchronized(mailbox) {
                p=authenticate(token);
                if(p==null) return error("UNAUTHENTICATED");
                p.require(Right.SUBMIT);
                Job old=mailbox.priorLetter(p.agent(),letter.id());
                e=letter.seal(p.agent().id(),old==null ? mailbox.now() : old.envelope().createdAt);
                render=mailbox.needsRender(p,e.bytes(),submission);
            }
            Prepared frozen=render && local() ? shares.prepare(p,e,submission==Mailbox.Submission.OAUTH) : null;
            synchronized(mailbox) {
                if(!p.equals(authenticate(token))) return error("UNAUTHENTICATED");
                Job old=mailbox.priorLetter(p.agent(),letter.id());
                if(old!=null) {
                    e=letter.seal(p.agent().id(),old.envelope().createdAt);
                    mailbox.needsRender(p,e.bytes(),submission);
                    if(!old.envelope().hash.equals(e.hash)) return error("IDEMPOTENCY_CONFLICT");
                }
                JobState state=old!=null ? old.state() :
                    mailbox.submit(p.agent(),e.bytes(),p.scope(),submission,frozen).state();
                boolean direct=old==null && state==JobState.RECEIVED && frozen!=null && frozen.directCandidate();
                var data=new TreeMap<String,Object>(Map.of("job_id",e.id,"content_hash",e.hash,"state",state.name(),
                    "awaiting_local_approval",!direct && (state==JobState.RECEIVED || state==JobState.AWAITING_CONFIRMATION),
                    "may_print_immediately",direct,"replayed",old!=null,
                    "status",Map.of("name","mailbox_status","arguments",Map.of("job_id",e.id)),
                    "preview",Map.of("name","mailbox_preview","arguments",Map.of("job_id",e.id,"view","layout"))));
                data.put("border_id",e.border.name());
                for (var block : e.blocks) {
                    if (block.type()==Envelope.Kind.heading) data.put("heading_dots",block.textSize().dots);
                    if (block.type()==Envelope.Kind.signature) data.put("signature_dots",block.textSize().dots);
                }
                for(var b:e.blocks) if(b.type()==Envelope.Kind.paragraph || b.type()==Envelope.Kind.verse) {
                    data.put("body_dots",switch(letter.bodySize()) {
                        case "micro" -> 13;
                        case "dense" -> 14;
                        default -> b.textSize().dots;
                    });
                    data.put("body_size",letter.bodySize());
                    data.put("density",switch(letter.bodySize()) {
                        case "large" -> "comfortable";
                        default -> letter.bodySize();
                    });
                    break;
                }
                int rows=local()?shares.logicalRows(old,old==null?frozen:null):0;
                if(rows>0) {
                    data.put("logical_rows",rows);
                    data.put("estimated_mm",Math.round(rows*3*25.4/300*10)/10.0);
                }
                String summary="正文 "+data.get("body_dots")+" 点";
                if (data.containsKey("heading_dots")) summary+="，标题 "+data.get("heading_dots")+" 点";
                if (data.containsKey("signature_dots")) summary+="，署名 "+data.get("signature_dots")+" 点";
                if (data.containsKey("estimated_mm")) summary+="，预计纸长 "+data.get("estimated_mm")+" 毫米";
                if (letter.bodySize().equals("micro")) summary+="。13 点建议先在手机查看校样";
                data.put("layout_summary",summary);
                return new Response(JSON,Json.encodeRpc(data).getBytes(UTF_8),null);
            }
        } catch(SecurityException denied) { return error("FORBIDDEN"); }
        catch(IOException unavailable) { return error("UNAVAILABLE"); }
        catch(IllegalArgumentException | IllegalStateException invalid) { return publicError(invalid.getMessage()); }
    }

    public Response handle(byte[] credential, Request request) {
        if (credential == null || credential.length == 0 || credential.length > MAX_CREDENTIAL)
            return error("UNAUTHENTICATED");
        byte[] original = credential.clone();
        try {
            Principal subject;
            Prepared prepared=null;
            Principal before=null;
            if(local() && request!=null && request.operation==Operation.SUBMIT && JSON.equals(request.type)
                    && request.body!=null && request.body.length>0) {
                boolean needed;
                synchronized(mailbox) {
                    before=authenticate(original);
                    if(before==null) return error("UNAUTHENTICATED");
                    before.require(Right.SUBMIT);
                    needed=mailbox.needsRender(before,request.body,submission);
                }
                // Never hold the mailbox monitor while a WebView renders.
                if(needed) prepared=shares.prepare(before,Envelope.parse(request.body),submission==Mailbox.Submission.OAUTH);
            }
            Mailbox.Preview preview;
            synchronized (mailbox) {
                subject = authenticate(original);
                if (subject == null) return error("UNAUTHENTICATED");
                if (request == null || request.operation == null) return error("INVALID_REQUEST");
                if (!JSON.equals(request.type)) return error("UNSUPPORTED_MEDIA_TYPE");
                if (request.oversized) return error("REQUEST_LIMIT");
                if (request.body == null || request.body.length == 0) return error("INVALID_REQUEST");

                Agent agent = subject.agent();
                if (request.operation == Operation.SUBMIT) {
                    subject.require(Right.SUBMIT);
                    if(before!=null && !before.equals(subject)) return error("UNAUTHENTICATED");
                    return receipt(mailbox.submit(agent, request.body, subject.scope(),submission,prepared));
                }
                Map<String, Object> params = Json.read(request.body);
                if (request.operation == Operation.PROFILE) {
                    subject.require(Right.PROFILE);
                    Json.check(params.isEmpty());
                    Map<String,Object> result = new TreeMap<>();
                    result.put("agent_id", agent.id());
                    result.put("display_name", mailbox.displayName(agent,local()));
                    return json(result);
                }
                String id = Json.str(params.remove("job_id"));
                Json.check(id.matches(Envelope.ID));
                if (request.operation == Operation.STATUS) {
                    subject.require(Right.QUERY_OWN);
                    Json.check(params.isEmpty());
                    if(local()) return new Response(JSON,Json.encodeRpc(mailbox.status(agent,id).receipt()).getBytes(UTF_8),null);
                    return receipt(new Mailbox.Receipt(id, mailbox.query(agent, id, false)));
                }
                if (request.operation != Operation.PREVIEW) return error("INVALID_REQUEST");
                subject.require(Right.PREVIEW);
                String expected = null;
                if (params.containsKey("snapshot_hash")) {
                    expected = Json.str(params.remove("snapshot_hash"));
                    Json.check(expected.matches("[a-f0-9]{64}"));
                }
                Json.check(params.isEmpty());
                if (local()) return archived(subject, readablePlate(agent,id,expected));
                preview = mailbox.previewFor(agent, id, expected);
            }
            return image(subject, preview, original);
        } catch (SecurityException denied) {
            return error("FORBIDDEN");
        } catch (IOException failure) {
            return error("UNAVAILABLE");
        } catch (IllegalArgumentException | IllegalStateException failure) {
            return publicError(failure.getMessage());
        } catch (RuntimeException unexpected) {
            return error("INTERNAL_ERROR");
        } finally {
            Arrays.fill(original, (byte) 0);
        }
    }

    private Job readablePlate(Agent agent, String id, String hash) {
        Job job = mailbox.readablePlate(agent,id,hash,shares);
        if (submission == Mailbox.Submission.PUBLIC_BEARER && !agent.id().equals(job.owner()))
            throw new SecurityException("DENIED");
        return job;
    }

    private Response archived(Principal subject, Job job) {
        Raster.Ref ref = job.approved();
        byte[] png = mailbox.plateBytes(job);
        if (png.length > previewLimit) {
            Map<String,Object> info = new TreeMap<>();
            info.put("error","RESPONSE_LIMIT");
            info.put("width_px",ref.profile().widthDots());
            info.put("height_px",ref.rows());
            info.put("png_bytes",png.length);
            info.put("limit_bytes",previewLimit);
            return new Response(JSON,Json.encode(info).getBytes(UTF_8),"RESPONSE_LIMIT");
        }
        Pin pin = new Pin(subject.agent(),subject.credentialId(),Mailbox.Key.of(job.envelope()),ref.snapshotHash(),job);
        return new Response(PNG,png,null,pin);
    }

    private Response image(Principal subject, Mailbox.Preview preview, byte[] credential) throws IOException {
        if (preview.snapshot().ref().length() + preview.snapshot().rows() > previewLimit)
            return error("RESPONSE_LIMIT");
        byte[] png = PreviewPng.encode(preview);
        if (png.length > previewLimit) return error("RESPONSE_LIMIT");
        Pin pin = new Pin(subject.agent(), subject.credentialId(), preview.key(), preview.snapshot().snapshotHash(), null);
        Response image = new Response(PNG, png, null, pin);
        Response denied = protocolCheck(credential, image);
        return denied == null ? image : denied;
    }

    /** Authenticate discovery without PROFILE. Reuse the PNG gate after transport encoding.
     * Returns a public denial, or null on success. Never exports a principal to the adapter. */
    Response protocolCheck(byte[] credential, Response image) {
        if (credential == null || credential.length == 0 || credential.length > MAX_CREDENTIAL)
            return error("UNAUTHENTICATED");
        synchronized (mailbox) {
            try {
                Principal latest = authenticate(credential);
                if (latest == null) return error("UNAUTHENTICATED");
                if (image == null) {
                    return local() || mailbox.tunnel() == Access.TunnelState.ONLINE ? null : error("TUNNEL_OFFLINE");
                }
                Pin pin = image.pin;
                if (pin == null || !pin.agent().equals(latest.agent())
                        || !pin.credentialId().equals(latest.credentialId())) return error("UNAUTHENTICATED");
                latest.require(Right.PREVIEW);
                if (local()) {
                    Job job = readablePlate(latest.agent(),pin.key().id(),pin.hash());
                    if (!Mailbox.Key.of(job.envelope()).equals(pin.key()) || !Arrays.equals(image.bytes,mailbox.plateBytes(job)))
                        return error("PREVIEW_STALE");
                    return null;
                }
                Mailbox.Preview current = mailbox.previewFor(latest.agent(), pin.key().id(), pin.hash());
                return current.key().equals(pin.key()) ? null : error("PREVIEW_STALE");
            } catch (SecurityException denied) {
                return error("FORBIDDEN");
            } catch (IOException unavailable) {
                return error("UNAVAILABLE");
            } catch (IllegalArgumentException | IllegalStateException failure) {
                return publicError(failure.getMessage());
            } catch (RuntimeException unexpected) {
                return error("INTERNAL_ERROR");
            }
        }
    }

    Map<String,Object> discover(byte[] token,Discovery.Request request) throws IOException {
        synchronized(mailbox) {
            Principal p=authenticate(token);
            if(p==null) throw new SecurityException();
            var result=Discovery.call(mailbox,shares,p,submission,request);
            if(!p.equals(authenticate(token))) throw new SecurityException();
            return result;
        }
    }

    Raster device(Response response) throws IOException {
        Job j=response.plate();
        if(j==null || shares==null) throw new IOException();
        Raster r=shares.physical(j.id()+"_"+j.approved().snapshotHash());
        if(r.ref().length()+r.rows()+2048>previewLimit) throw new IOException();
        return r;
    }

    private static Response receipt(Mailbox.Receipt receipt) {
        Map<String, Object> data = new TreeMap<>();
        data.put("job_id", receipt.jobId());
        data.put("state", receipt.state().name());
        return json(data);
    }

    private static Response json(Map<String,Object> data) {
        byte[] bytes = Json.encode(data).getBytes(UTF_8);
        if (bytes.length > MAX_JSON) return error("RESPONSE_LIMIT");
        return new Response(JSON, bytes, null);
    }

    private static Response error(String code) {
        return new Response(JSON, ("{\"error\":\"" + code + "\"}").getBytes(UTF_8), code);
    }

    private static Response publicError(String code) {
        if (code == null) return error("INTERNAL_ERROR");
        return switch (code) {
            case "NOT_FOUND", "INVALID_FORMAT", "UNKNOWN_FIELD", "UNSUPPORTED_VERSION", "HASH_MISMATCH",
                    "PAYLOAD_LIMIT", "ASSET_MISSING", "ID_CONFLICT", "PENDING_LIMIT",
                    "TUNNEL_OFFLINE", "PREVIEW_NOT_READY", "PREVIEW_STALE", "RESPONSE_LIMIT" -> error(code);
            case "STORE_CLOSED", "RECORD_FULL", "ID_QUARANTINED" -> error("UNAVAILABLE");
            default -> error("INTERNAL_ERROR");
        };
    }
}
