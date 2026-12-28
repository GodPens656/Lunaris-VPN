//! Local loopback TLS/HTTP only; the bundled private key and CA are generated fixtures
//! and MUST NOT be trusted by or used outside this test module.
use super::*;
use crate::{engine::Host, latency::Latency, models::{CoreState, Profile, Settings, SubscriptionHwid}, storage::{Repository, MAGIC}};
use async_trait::async_trait;
use std::sync::Arc;
use tokio::{io::{AsyncRead, AsyncReadExt, AsyncWrite, AsyncWriteExt}, net::TcpListener, task::JoinHandle};
use tokio_rustls::TlsAcceptor;
use rustls::{pki_types::{CertificateDer, PrivateKeyDer, PrivatePkcs8KeyDer}, ServerConfig};

const CA: &str = r#"-----BEGIN CERTIFICATE-----
MIIDMTCCAhmgAwIBAgIUUxS5LhVccdIxQ4YOeW6VLPdjqNIwDQYJKoZIhvcNAQEL
BQAwHzEdMBsGA1UEAwwUTHVuYXJpcyBUZXN0IE9ubHkgQ0EwIBcNMjYxMjI1MjAx
NzAwWhgPMjEyNjEyMDEyMDE3MDBaMB8xHTAbBgNVBAMMFEx1bmFyaXMgVGVzdCBP
bmx5IENBMIIBIjANBgkqhkiG9w0BAQEFAAOCAQ8AMIIBCgKCAQEA22Uhd1wpUdEZ
0Ey9qVgHQeLwirBk6UVAKZ7841Tg9QUkychq5Lg9cEiCYkar4oT9VzmDLhivOslM
GyxMd0w9zrEdMoCKzenDlrP0Hma7aXcazgsnVhzX/GMoqpb8LGywyIpPfOUHCMM9
P5BzVasHf2V7Qv5yMlR0ouOtg4oLWBkoDYm4gllhs7DGzBDx+nKuIikrEiRsM3Ie
RevKKe1Zkeu63CumO1agvfzseDKr3fPXvvDgRQLT9IHpMR6EBCz4wSkp+NkHQLh1
bbsnsoKDH27OhD0UBMQNmh3ROWXbg3bmRhPCMVSndlE/v1V6ORDhpG/+UYYQYYRt
ctqmzgm/fQIDAQABo2MwYTAdBgNVHQ4EFgQUisD+Bx8L9lEv0GEDubz/HvRA414w
HwYDVR0jBBgwFoAUisD+Bx8L9lEv0GEDubz/HvRA414wDwYDVR0TAQH/BAUwAwEB
/zAOBgNVHQ8BAf8EBAMCAQYwDQYJKoZIhvcNAQELBQADggEBALIeYlBEhof2tmKY
mGBz0YSzVR0xcfX1ELBkqykXQbvD488htmHUbugXwyqd2Ju2a9PWHFgPJgA7oCaF
cFuCLhdICq9Y3Q3bB08t5qWatJu3vghpIHwJcXdz4sUWQijEEM4EqBepg8SJ9X44
DgffbKHkdj9CKr6r5dtrhYFsXnfOLvXB0B+CtNdpOLnLlcJrzAmPcHsXTudMEj80
KVXahkY8Tb6YU38NrB9qOSLxCOPDMh6jVeVYes8rnvPT9MMPQjqP8pHKmRXewv77
wUeMJm7ws7MibH6YheT4cFVQkCK3cgj3fZAbry5wk83gY8+Gdc032bCQrJuuCIj5
8LExdbM=
-----END CERTIFICATE-----
"#;
const CERT: &str = "MIIDVjCCAj6gAwIBAgIUcpVMfHmqD2jJLBzyOsVKJVHRyNwwDQYJKoZIhvcNAQELBQAwHzEdMBsGA1UEAwwUTHVuYXJpcyBUZXN0IE9ubHkgQ0EwIBcNMjYxMjI1MjAxNzAxWhgPMjEyNjEyMDEyMDE3MDFaMBQxEjAQBgNVBAMMCWxvY2FsaG9zdDCCASIwDQYJKoZIhvcNAQEBBQADggEPADCCAQoCggEBANFuCoZm5h60n6jYyZiLievhM9cYe0PEjE/VZoPnjz7p2NhDIqIv2jgNyLf/Cp3mRCav3+mhFO58i/ajXuCQqWG+5utWXXk4aQOaIU0X8ugSHZNKz3HA93SqsX8t03fD6GKFHlYs210fP0F6vyOkD2rLn2BNTT5lR0Z/elgNheuwSvvCkDZWgs/1UNFs2dVcifHmHRHZrhw/uHKpbQnMF7AnbF3jS91TdCD+wHHrVDl/ibNJ+Ibg7GspZgMrXm20p4qR/mLo9568ZiFW4ByHXexzdKWqc9vjV8a8KbOAypYfnWLhBl4FPJweUFIjDVo/v+E3gkeK6Yq57nPjfmvdXWMCAwEAAaOBkjCBjzAMBgNVHRMBAf8EAjAAMA4GA1UdDwEB/wQEAwIFoDATBgNVHSUEDDAKBggrBgEFBQcDATAaBgNVHREEEzARgglsb2NhbGhvc3SHBH8AAAEwHQYDVR0OBBYEFDtpoCtMAF0METJ2q6ye7ikVYk7VMB8GA1UdIwQYMBaAFIrA/gcfC/ZRL9BhA7m8/x70QONeMA0GCSqGSIb3DQEBCwUAA4IBAQBxzokgWEx+fPPAebsqAKA1KCcv5SM33KVk1TSm27WzL4YZAoDDcchPOvWuFbBg8ynzFJCrc5E1moZG/+xoCkkrxS+HdWvsP5RZsFFQykgrygQNhD+H+KG334lEcX8VBTfM43e6Wsk9wspuOZ3+Eqn3SVJtr3s3uJU60IOHu4/3hipzS7li/QzgW7YH6/ZJaar+YP1rWTx7LLLSR5qXqg2sr8X6aqlJT8YDPGmZpjqlY5a0+1MgY0wwEMBDOlFCx3Q+OGM8lNtK3sgRUhbcexzEHesBZA9lMKUZjC0hpQSpa/AzE3mezF/1/vSUe3M32OAKR97YwNOnYDy63XxlLDyj";
const KEY: &str = "MIIEvAIBADANBgkqhkiG9w0BAQEFAASCBKYwggSiAgEAAoIBAQDRbgqGZuYetJ+o2MmYi4nr4TPXGHtDxIxP1WaD548+6djYQyKiL9o4Dci3/wqd5kQmr9/poRTufIv2o17gkKlhvubrVl15OGkDmiFNF/LoEh2TSs9xwPd0qrF/LdN3w+hihR5WLNtdHz9Ber8jpA9qy59gTU0+ZUdGf3pYDYXrsEr7wpA2VoLP9VDRbNnVXInx5h0R2a4cP7hyqW0JzBewJ2xd40vdU3Qg/sBx61Q5f4mzSfiG4OxrKWYDK15ttKeKkf5i6PeevGYhVuAch13sc3SlqnPb41fGvCmzgMqWH51i4QZeBTycHlBSIw1aP7/hN4JHiumKue5z435r3V1jAgMBAAECggEAEyBwUviwKOW+HyGNZ80hT4BFx8MzSWvN6gycoYyoXHU8RKP8/xWiYbQrPK1M6ZbPapPCvgeOwykaGfBZsztYUiupKJ0T9Foz3Qxai5FAXJ7Vl093GqB7o8ANwzEK5ck9PqIsXxpsU644N2Ffy4ApmEtNxvHIYtvFDVSJy+OQSNyqkK1Uuk53PjFF0sNLyWE49CwiA6R1HRfX8Z3UWgTbyrP2q0MKTcpq244d79nqYHwI2uabIbd7CgYets9jFat8sOoHWN7XTBHaDRWbxnRvdkYNzFXyeh5VY/dC5f1ArM7ps+DsrVrCXgVUzEYWHBe5D7WpEl2z3UiV9/o6gS3U4QKBgQDyVBBrof3Q7NFfBoVcE3CEau9TyYBsliXwEDYSi9qq0pZ6/D9ilZAGLuI389rWu66U3lN+GoZxWwtdVZz8uMOs1OU1ZiM01JfDBu9yWYw4tkm7X4BBEIUwp56NipAZ+3zGvfJRI4ulw+pb8CyDEHqwj/S0ncavwfh7M+qcH+ierQKBgQDdPtNF9N9xh/y1V1Erb9CpibZAMjricsjCGyV7kymxFw+oebCs90QAI5IBMbW4TI4BQKe/0Bkmp10h9W+ekVwXb0y9AGLAq0x3WdWDfJlfuIWX3grFAxtWL4MODIidAyEprBALsyvB7LBiQ7qO/D8427kpIqlw6rmrV3Wc3JC+TwKBgE8g1BvRUagfLF7zKije0CbtJCkf6yeJ/+lb4cw8jrKpASo3pBr064qZVJUgs5zavC8wSeMrlir9p8BabGC5lGujORUuvOBLayLr6NRWGUuLepgMnzyfwF4a3dMqI9PYIu5ip/WGvdrrFmPfESna/7UXzLgNrQtHM3RHh5xjbvohAoGAPJxTgNy+wfmBL6TGJeIyBeAmP5wDKbpMaXDKafo897jbn0oHLrtms6sK+qzFncHLPWibDB9UZJSBHSaB96zWz8y79yM96o6DGkdQCP9/fQut/Zbk2Ggrewb1Hkosuub6lNIAa1QgbrYK9ECdwUI1h7waE7zdMoP7bYc+P0Tlml0CgYAKNtE3TUuMjbYeDzMyPROzpI4Tn18Tgmz1x1nBJJWRJyc8gbG1Obcp3ifCqLFl++w+5GGz70/qNQtTxSlRFJ41xHRA0ppqnPGJfIbXXBV1qGBPJssKtsFIyLws5BDkMecQDgDy2N04LcaeyoqII3kA3dJ4o1/ulo0fSLcXOEwSmA==";
fn test_client() -> reqwest::Client {
    let _ = rustls::crypto::ring::default_provider().install_default();
    reqwest::Client::builder().no_proxy().redirect(reqwest::redirect::Policy::none())
        .add_root_certificate(reqwest::Certificate::from_pem(CA.as_bytes()).unwrap())
        .timeout(Duration::from_secs(5)).build().unwrap()
}

fn tls_acceptor() -> TlsAcceptor {
    let config=ServerConfig::builder_with_provider(Arc::new(rustls::crypto::ring::default_provider()))
        .with_safe_default_protocol_versions().unwrap().with_no_client_auth()
        .with_single_cert(vec![CertificateDer::from(parser::unbase64(CERT).unwrap())],
                          PrivateKeyDer::Pkcs8(PrivatePkcs8KeyDer::from(parser::unbase64(KEY).unwrap()))).unwrap();
    TlsAcceptor::from(Arc::new(config))
}
fn response(extra: &str, body: &str) -> String {
    format!("HTTP/1.1 200 OK\r\nConnection: close\r\nContent-Type: text/plain\r\nContent-Length: {}\r\n{}\r\n{}", body.len(), extra, body)
}
fn redirect(location: &str) -> String {
    format!("HTTP/1.1 302 Found\r\nConnection: close\r\nContent-Length: 0\r\nLocation: {location}\r\n\r\n")
}
async fn exchange(mut socket: impl AsyncRead + AsyncWrite + Unpin, reply: String) -> String {
    let mut request=Vec::new();
    let mut buf=[0;512];
    loop {
        let read=socket.read(&mut buf).await.unwrap();
        assert_ne!(read,0);
        request.extend_from_slice(&buf[..read]);
        if request.windows(4).any(|x|x==b"\r\n\r\n"){break;}
        assert!(request.len() < 8192);
    }
    socket.write_all(reply.as_bytes()).await.unwrap();
    socket.flush().await.unwrap();
    socket.shutdown().await.unwrap();
    String::from_utf8(request).unwrap()
}
fn serve(listener: TcpListener, tls: bool, replies: Vec<String>) -> JoinHandle<Vec<String>> {
    tokio::spawn(async move {
        let acceptor=tls.then(tls_acceptor);
        let mut requests=Vec::new();
        for reply in replies {
            let (socket,peer)=listener.accept().await.unwrap();
            assert!(peer.ip().is_loopback());
            let request=if let Some(ref acceptor)=acceptor {
                exchange(acceptor.accept(socket).await.unwrap(), reply).await
            } else {
                exchange(socket,reply).await
            };
            requests.push(request);
        }
        requests
    })
}
fn header(request: &str, key: &str) -> Option<String> {
    request.lines().filter_map(|line|line.split_once(':')).find(|(name,_)| name.eq_ignore_ascii_case(key))
        .map(|(_,value)|value.trim().to_owned())
}
fn hwid(request: &str) -> Option<String> { header(request, "x-hwid") }
fn model(request: &str) -> Option<String> { header(request, "x-device-model") }
async fn listen() -> TcpListener { TcpListener::bind("127.0.0.1:0").await.unwrap() }
fn addr(listener: &TcpListener, scheme: &str) -> String { format!("{scheme}://{}",listener.local_addr().unwrap()) }
const BODY: &str = "trojan://fake@server.example:443";

#[tokio::test]
async fn headers_default_and_same_origin_redirect_but_none_when_disabled() {
    let socket=listen().await; let origin=addr(&socket,"https");
    let id=SubscriptionHwid::new().for_origin(&validate_url(&origin).unwrap());
    let server=serve(socket,true,vec![redirect("/final"),response("",BODY),response("",BODY)]);
    let client=test_client();
    fetch_with_client(&format!("{origin}/start"),Some(&id),Some("Samsung Galaxy S25"),client.clone()).await.unwrap();
    fetch_with_client(&format!("{origin}/disabled"),None,Some("Samsung Galaxy S25"),client).await.unwrap();
    let requests=server.await.unwrap();
    assert_eq!(hwid(&requests[0]).as_deref(),Some(id.as_str()));
    assert_eq!(hwid(&requests[1]).as_deref(),Some(id.as_str()));
    assert_eq!(hwid(&requests[2]),None);
    assert_eq!(model(&requests[0]).as_deref(),Some("Samsung Galaxy S25"));
    assert_eq!(model(&requests[1]).as_deref(),Some("Samsung Galaxy S25"));
    assert_eq!(model(&requests[2]),None);
    assert_eq!(header(&requests[0],"x-device-os"),None);
    assert_eq!(header(&requests[0],"x-ver-os"),None);
}
#[tokio::test]
async fn crossing_origin_strips_hwid_even_if_redirect_returns_to_origin() {
    let first=listen().await; let initial=addr(&first,"https");
    let second=listen().await;let other=addr(&second,"https");
    let id=SubscriptionHwid::new().for_origin(&validate_url(&initial).unwrap());
    let a=serve(first,true,vec![redirect(&format!("{other}/cross")),response("",BODY)]);
    let b=serve(second,true,vec![redirect(&format!("{initial}/end"))]);
    fetch_with_client(&format!("{initial}/start"),Some(&id),Some("Windows PC"),test_client()).await.unwrap();
    let aa=a.await.unwrap();let bb=b.await.unwrap();
    assert_eq!(hwid(&aa[0]).as_deref(),Some(id.as_str()));
    assert_eq!(hwid(&bb[0]),None); assert_eq!(hwid(&aa[1]),None);
    assert_eq!(model(&aa[0]).as_deref(),Some("Windows PC"));
    assert_eq!(model(&bb[0]),None); assert_eq!(model(&aa[1]),None);
}
#[tokio::test]
async fn cleartext_and_plain_fetch_never_send_id() {
    let socket=listen().await;let origin=addr(&socket,"http");
    let server=serve(socket,false,vec![response("",BODY),response("",BODY)]);
    fetch_with_client(&origin,Some("DUMMY_ID"),Some("Windows PC"),test_client()).await.unwrap();
    fetch(&origin).await.unwrap();
    let requests=server.await.unwrap();
    assert!(requests.iter().all(|request| hwid(request).is_none() && model(request).is_none()));
}
#[tokio::test]
async fn blocked_or_limit_keeps_id_and_returns_error_not_placeholder() {
    for header in ["x-hwid-max-devices-reached: true\r\n", "x-hwid-blocked: 1\r\n", "x-hwid-not-supported: true\r\n"] {
        let socket=listen().await;let origin=addr(&socket,"https");
        let server=serve(socket,true,vec![response(header,BODY)]);
        let result=fetch_with_client(&origin,Some("CACHED-ID"),Some("Android"),test_client()).await;
        assert!(result.is_err());
        assert_eq!(hwid(&server.await.unwrap()[0]).as_deref(),Some("CACHED-ID"));
    }
}

struct TestHost;
#[async_trait]
impl Host for TestHost {
    async fn encrypt(&self,data:&[u8])->Result<Vec<u8>> { Ok(data.iter().map(|b|b ^ 0xa5).collect()) }
    async fn decrypt(&self,data:&[u8])->Result<Vec<u8>> { self.encrypt(data).await }
    async fn snapshot(&self)->Result<CoreState> { Ok(Default::default()) }
    async fn connect(&self,_:&Profile,_:&Settings)->Result<CoreState> { panic!("no actual connection") }
    async fn disconnect(&self)->Result<CoreState> { Ok(Default::default()) }
    async fn probe(&self,_:&Profile,_:&Settings)->Latency { panic!("no real probe") }
}

#[tokio::test]
async fn encrypted_legacy_migration_stability_opt_out_and_new_installations() {
    let dir=tempfile::tempdir().unwrap();
    // Legacy persisted records did not contain HWID nor the toggle.
    let mut bytes=MAGIC.to_vec();
    bytes.extend(TestHost.encrypt(br#"{"settings":{"update_on_start":false}}"#).await.unwrap());
    std::fs::write(dir.path().join("state.enc"),bytes).unwrap();
    let host=Arc::new(TestHost);
    let mut repo=Repository::open(dir.path().into(),host.clone()).await.unwrap();
    assert!(repo.state.settings.send_hwid);
    assert!(repo.state.subscription_hwid.is_none());
    assert_eq!(repo.subscription_hwid("http://one.example/path").await.unwrap(),None);
    assert!(repo.state.subscription_hwid.is_none());
    let id=repo.subscription_hwid("https://one.example/sub/secret").await.unwrap().unwrap();
    let other=repo.subscription_hwid("https://two.example/sub/secret").await.unwrap().unwrap();
    assert_eq!(id.len(),36); assert_ne!(id,other);
    assert!(uuid::Uuid::parse_str(&id).unwrap().get_version_num()==4);
    assert_eq!(repo.subscription_hwid("https://ONE.example:443/path").await.unwrap(),Some(id.clone()));
    assert_ne!(repo.subscription_hwid("https://one.example:8243/path").await.unwrap(),Some(id.clone()));
    assert!(!format!("{:?}",repo.state.subscription_hwid).contains(&id));
    drop(repo);
    let mut repo=Repository::open(dir.path().into(),host.clone()).await.unwrap();
    assert_eq!(repo.subscription_hwid("https://one.example/new").await.unwrap(),Some(id.clone()));
    let mut state=repo.state.clone(); state.settings.send_hwid=false;repo.commit(state).await.unwrap();
    drop(repo);
    let mut repo=Repository::open(dir.path().into(),host.clone()).await.unwrap();
    assert_eq!(repo.subscription_hwid("https://one.example/new").await.unwrap(),None);
    let mut state=repo.state.clone(); state.settings.send_hwid=true;repo.commit(state).await.unwrap();
    assert_eq!(repo.subscription_hwid("https://one.example/again").await.unwrap(),Some(id.clone()));
    let newdir=tempfile::tempdir().unwrap();
    let mut other_repo=Repository::open(newdir.path().into(),host.clone()).await.unwrap();
    assert_ne!(other_repo.subscription_hwid("https://one.example/path").await.unwrap(),Some(id));
}

#[tokio::test]
async fn model_header_preserves_utf8_and_fails_closed_for_injections() {
    let source=listen().await; let origin=addr(&source,"https");
    let server=serve(source,true,vec![response("",BODY),response("",BODY)]);
    let id=SubscriptionHwid::new().for_origin(&validate_url(&origin).unwrap());
    fetch_with_client(&origin,Some(&id),Some("Пример Телефон 9"),test_client()).await.unwrap();
    fetch_with_client(&origin,Some(&id),Some("foo\r\nX-Forged: injected"),test_client()).await.unwrap();
    let requests=server.await.unwrap();
    assert_eq!(model(&requests[0]).as_deref(),Some("Пример Телефон 9"));
    assert_eq!(model(&requests[1]),None);
    assert_eq!(header(&requests[1],"X-Forged"),None);
    assert_eq!(hwid(&requests[1]),Some(id));
}
#[test]
fn manufacturer_and_model_have_safe_fallback_and_utf8_limit() {
    assert_eq!(device_model_name("Samsung","Galaxy S25","Android"),"Samsung Galaxy S25");
    assert_eq!(device_model_name("Samsung","SAMSUNG SM-S938B","Android"),"SAMSUNG SM-S938B");
    assert_eq!(device_model_name("Dell","XPS 13","Windows PC"),"Dell XPS 13");
    assert_eq!(device_model_name("Default string","MateBook 14","Windows PC"),"MateBook 14");
    for invalid in ["", "UNKNOWN", "To Be Filled By O.E.M.", "System Product Name", "\r\nhello", "one\0two"] {
        assert_eq!(device_model_name("Example Brand",invalid,"Windows PC"),"Windows PC");
    }
    let long="Телефон".repeat(90);
    let name=device_model_name("Vendor",&long,"Android");
    assert!(name.len()<=96 && name.chars().count()>1);
    let label=device_model_name("Brand","AB\u{202e}CD","Android");
    assert_eq!(label,"Brand AB CD");
}
