package org.agentmailbox.app.core;
import static org.agentmailbox.app.core.CoreTest.*;
import static org.agentmailbox.app.core.AdminTest.*;
import static org.agentmailbox.app.core.TransportTest.E;
import org.agentmailbox.app.core.Access.*;
public class LifetimeTest {
    public static void main(String[] args) throws Exception {
        TransportTest.diskCase(dir -> {
            byte[] old, recent, timed;
            try(var q=fresh(new FileStore(dir))) {
                var a=q.admin(ADMIN);
                var first=a.issue(DEMO,RIGHTS,null);
                old=first.take();
                timed=a.issue(DEMO,RIGHTS,NOW.plusSeconds(30*86400)).take();
                recent=a.issue(DEMO,RIGHTS,null).take();
                eq(q.authenticate(old).agent(),DEMO);
                eq(q.authenticate(recent).agent(),DEMO);
                q.submit(DEMO,E.bytes(),RIGHTS,true);
                a.revoke(DEMO,first.id());
                a.setEnabled(DEMO,false);
                eq(q.authenticate(recent)==null,true);
                a.setEnabled(DEMO,true);
                eq(q.authenticate(old)==null,true);
                eq(a.sessionEpoch(DEMO),1);
            }
            for(int day:new int[]{30,366,3650}) try(var q=reopen(new FileStore(dir),NOW.plusSeconds(day*86400L))) {
                eq(q.authenticate(recent).agent(),DEMO);
                eq(q.authenticate(old)==null,true);
                eq(q.authenticate(timed)==null,true);
                eq(q.jobs().size(),1);
            }
            try(var q=reopen(new FileStore(dir),NOW.plusSeconds(3651L*86400))) {
                q.admin(ADMIN).delete(DEMO);
                eq(q.jobs().size(),1);
                eq(q.admin(ADMIN).credentials(DEMO).size(),0);
                eq(q.authenticate(recent)==null,true);
            }
        });
        System.out.println("PASS indefinite, rotation, logout, persisted revocation and deletion");
    }
}
