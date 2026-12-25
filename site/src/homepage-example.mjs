export const routeExample = appRegistrationExample();

/** Excerpts that show each reason to choose Shoostr. */
export const reasonExamples = {
    routes: routesExample(),
    test: httpTestExample(),
    json: jsonCodecExample(),
    group: groupRulesExample(),
    events: serverSentEventsExample(),
    jetty: jettyConfigurationExample(),
};

function appRegistrationExample() {
    return `import io.github.suppierk.shoostr.Shoostr;

public class App {
  public static void main(String[] args) throws Exception {
    new Shoostr()
      .routes(routes -> routes
        .get("/hello", (req, res) -> res.text("Hi!")))
      .start();
  }
}`;
}

function routesExample() {
    return `new Shoostr()
  .routes(routes -> routes
    .get("/notes", (req, res) -> res.text("All notes"))
    .post("/notes", (req, res) -> res.status(201).text("Saved")))
  .start();`;
}

function httpTestExample() {
    return `var app = new Shoostr()
  .routes(routes -> routes
    .get("/hello", (req, res) -> res.text("Hi!")));

try (var test = TestServer.start(app)) {
  var response = test.send(request -> request.path("/hello"));
  assertEquals(200, response.statusCode());
}`;
}

function jsonCodecExample() {
    return `new Shoostr()
  .codec(new JsonCodec())
  .routes(routes -> routes
    .post("/users", (req, res) ->
      res.body(MediaType.APPLICATION_JSON, req.body(User.class))))
  .start();`;
}

function groupRulesExample() {
    return `new Shoostr()
  .routes(routes -> routes
    .path("/admin", admin -> admin
      .exception(IllegalStateException.class, (error, req, res) ->
        res.status(409).text("Already running"))
      .post("/rebuild", Jobs::rebuild)))
  .start();`;
}

function serverSentEventsExample() {
    return `new Shoostr()
  .routes(routes -> routes
    .sse("/ticks", (req, res) -> {
      var events = res.startEventStream();
      events.send("starting");
      events.send("complete");
    }))
  .start();`;
}

function jettyConfigurationExample() {
    return `new Shoostr()
  .modifyHttpConfiguration(http -> http.setOutputBufferSize(65_536))
  .modifyServer(server -> server.setDumpAfterStart(true))
  .routes(routes -> routes
    .get("/hello", (req, res) -> res.text("Hi!")))
  .start();`;
}
