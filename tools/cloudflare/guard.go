// Mailbox-specific additions, linked only into our Android build of cloudflared.
// No logging of arguments, configuration, request headers or raw upstream errors.
package mailboxguard

import (
 "bufio"
 "encoding/json"
 "fmt"
 "io"
 "os"
 "regexp"
 "strings"
)

var pipe = os.Stdout
var Key, Host, Token string
const Origin = "http://127.0.0.1:18766"

func Boot() {
 null,err:=os.OpenFile(os.DevNull,os.O_WRONLY,0)
 if err!=nil { os.Exit(2) }
 os.Stdout=null
 os.Stderr=null
 in:=bufio.NewReaderSize(os.Stdin,16384)
 raw,err:=in.ReadString('\n')
 if err!=nil || len(raw)>16384 {os.Exit(2)}
 fields:=strings.Split(strings.TrimSuffix(raw,"\n")," ")
 if len(fields)!=3 || len(fields[0])!=43 {os.Exit(2)}
 Key,Host,Token=fields[0],fields[1],fields[2]
 go func(){io.Copy(io.Discard,in);os.Exit(0)}()
}
func Quick(url string) {
 if Host!="" || !regexp.MustCompile(`^https://[a-z0-9-]+\.trycloudflare\.com$`).MatchString(url){os.Exit(3)}
 fmt.Fprintln(pipe,"URL "+url)
}
func Edge(){fmt.Fprintln(pipe,"EDGE")}
func Reject(err error) {
 s:=strings.ToLower(err.Error())
 if strings.Contains(s,"unauthor") || strings.Contains(s,"authentication") || strings.Contains(s,"invalid tunnel") || strings.Contains(s,"tunnel not found") { Auth() }
}
func Auth(){fmt.Fprintln(pipe,"AUTH");os.Exit(4)}
func Route(){fmt.Fprintln(pipe,"ROUTE")}
func Config(raw []byte) []byte {
 // Never let a control-plane update redirect to the local Bearer port,
 // enable private networking, rewrite Host or inject an origin override.
 type rule struct { Hostname string `json:"hostname,omitempty"`; Service string `json:"service"`; Path string `json:"path,omitempty"` }
 var doc struct{ Ingress []rule `json:"ingress"` }
 if json.Unmarshal(raw,&doc)!=nil || Host=="" || len(doc.Ingress)!=2 ||
    doc.Ingress[0]!=(rule{Host,Origin,""}) || doc.Ingress[1]!=(rule{"","http_status:404",""}) {
    fmt.Fprintln(pipe,"INVALID_ROUTE");os.Exit(5)
 }
 safe,_:=json.Marshal(doc)
 return safe
}
