// The worked example's made-up backend: a stand-in Bluesky AppView, programmed into MockServer,
// whose feed has a post linking to a live poll card. The card's record names the poll server's
// stream; MockServer forwards the stream's requests there. Everything else gets a 404, so nothing
// reaches the real network.

const NOW = "2026-12-09T21:00:00.000Z";
const PEOPLE = {
  lin: ["did:plc:linparkdemo00000000000001", "lin.bsky.social", "Lin Park"],
  ada: ["did:plc:adaokafordemo000000000002", "ada.bsky.social", "Ada Okafor"],
};

/** The host the card's stream is at, as the app sees it; MockServer forwards it to the server. */
export const POLL_HOST = "polls.example.com";
export const POLL_ID = "next-ui";

export const POLL = {
  id: POLL_ID,
  question: "What should our next app's UI be written in?",
  options: [
    { label: "Compose Multiplatform", votes: 41 },
    { label: "SwiftUI", votes: 27 },
    { label: "Flutter", votes: 19 },
    { label: "React Native", votes: 12 },
  ],
};

const cid = (n) => "bafyreib" + String(n).padStart(52, "0").replaceAll("0", "a");

function profile(who) {
  const [did, handle, displayName] = PEOPLE[who];
  return { did, handle, displayName, labels: [], viewer: {}, createdAt: "2024-01-01T00:00:00.000Z" };
}

function postView(who, rkey, n, text, minutes, embed, counts) {
  const createdAt = new Date(Date.parse(NOW) - minutes * 60_000).toISOString();
  const record = { $type: "app.bsky.feed.post", text, createdAt, langs: ["en"] };
  if (embed) record.embed = embed.record;
  const view = {
    uri: `at://${PEOPLE[who][0]}/app.bsky.feed.post/${rkey}`,
    cid: cid(n),
    author: profile(who),
    record,
    replyCount: counts[0],
    repostCount: counts[1],
    likeCount: counts[2],
    quoteCount: 0,
    indexedAt: createdAt,
    viewer: {},
    labels: [],
  };
  if (embed) view.embed = embed.view;
  return view;
}

function external(uri, title, description) {
  const external = { uri, title, description };
  return {
    record: { $type: "app.bsky.embed.external", external },
    view: { $type: "app.bsky.embed.external#view", external },
  };
}

const CARD_RKEY = "3lpollcard01";

/** The feed: a link, and a post whose link card is a live poll card's page. */
function feed() {
  const [adaDid] = PEOPLE.ada;
  return {
    feed: [
      {
        post: postView(
          "lin", "3llink000001", 10,
          "Server-driven cards in a Bluesky client: the template comes from a signed catalog, " +
            "the post carries only the data.",
          4,
          external(
            "https://livery.coo.ee/getting-started/",
            "Livery: server-driven Remote Compose templates",
            "Signed template catalogs, data contracts and players for Android, iOS and the web.",
          ),
          [3, 5, 31],
        ),
      },
      {
        post: postView(
          "ada", "3lpoll000001", 20, "Settling an argument. Vote!", 12,
          external(
            `https://rc.schimke.ee/p/${adaDid}/c/${CARD_RKEY}`,
            `Poll: ${POLL.question}`,
            "Open in an app that plays Remote Compose cards to vote.",
          ),
          [4, 2, 18],
        ),
      },
    ],
  };
}

/** The `ee.schimke.rc.card` record: its data for readers without the stream, and the stream. */
function cardRecord(stream) {
  const [adaDid] = PEOPLE.ada;
  const total = POLL.options.reduce((sum, o) => sum + o.votes, 0);
  return {
    uri: `at://${adaDid}/ee.schimke.rc.card/${CARD_RKEY}`,
    cid: cid(30),
    value: {
      $type: "ee.schimke.rc.card",
      contract: "social/poll@1",
      data: {
        question: POLL.question,
        summary: `${total} votes`,
        options: POLL.options.map((o) => ({
          label: o.label,
          share: o.votes / total,
          result: `${Math.round((100 * o.votes) / total)}%`,
        })),
      },
      live: { url: `https://${POLL_HOST}/rc/${POLL_ID}`, stream },
      text: `Poll: ${POLL.question} ${POLL.options.map((o) => o.label).join(" / ")}`,
      createdAt: NOW,
    },
  };
}

function generator(rkey, name) {
  return {
    view: {
      uri: `at://did:plc:z72i7hdynmk6r22z27h6tvur/app.bsky.feed.generator/${rkey}`,
      cid: cid(91),
      did: "did:web:discover.bsky.app",
      creator: profile("lin"),
      displayName: name,
      description: name,
      likeCount: 1000,
      labels: [],
      viewer: {},
      indexedAt: NOW,
    },
    isOnline: true,
    isValid: true,
  };
}

const json = (body) => ({
  statusCode: 200,
  headers: { "Content-Type": ["application/json"] },
  body: { type: "STRING", string: JSON.stringify(body), contentType: "application/json" },
});

/**
 * MockServer's expectations: the AppView, the poll's stream forwarded to [pollServer], and a 404
 * for the rest. Higher priority matches first.
 */
export function expectations({ stream, pollServer }) {
  const poll = new URL(pollServer);
  const xrpc = (method, response, extra = {}) => ({
    httpRequest: { path: `/xrpc/${method}`, ...extra },
    httpResponse: response,
    priority: 10,
  });
  return [
    xrpc("app.bsky.unspecced.getTrends", json({ trends: [] })),
    xrpc("app.bsky.feed.getFeedGenerator", json(generator("whats-hot", "Discover")), {
      queryStringParameters: { feed: [".*whats-hot"] },
    }),
    xrpc("app.bsky.feed.getFeedGenerator", json(generator("herons", "Herons")), {
      queryStringParameters: { feed: [".*herons"] },
    }),
    xrpc("app.bsky.feed.getFeed", json(feed())),
    xrpc("com.atproto.repo.getRecord", json(cardRecord(stream)), {
      queryStringParameters: { collection: ["ee.schimke.rc.card"] },
    }),
    xrpc("app.bsky.actor.getProfile", json(profile("ada"))),
    xrpc("app.bsky.labeler.getServices", json({ views: [] })),
    {
      // The live card's stream: the poll server answers it.
      httpRequest: { headers: { Host: [POLL_HOST] }, path: "/rc/.*" },
      httpOverrideForwardedRequest: {
        requestOverride: {
          headers: { Host: [poll.host] },
          socketAddress: { host: poll.hostname, port: Number(poll.port), scheme: "HTTP" },
          secure: false,
        },
      },
      priority: 20,
    },
    {
      httpRequest: { path: ".*" },
      httpResponse: {
        statusCode: 404,
        headers: { "Content-Type": ["application/json"] },
        body: { type: "STRING", string: '{"error":"NotFound","message":"mocked backend"}' },
      },
      priority: 0,
    },
  ];
}

/** The card catalog's files, as the GitHub release assets the app fetches. */
export function catalogExpectations(files) {
  return files.map(({ name, bytes }) => ({
    httpRequest: {
      headers: { Host: ["github.com"] },
      path: `/yschimke/heron/releases/download/rc-cards/${name}`,
    },
    httpResponse: {
      statusCode: 200,
      headers: {
        "Content-Type": [name.endsWith(".json") ? "application/json" : "application/octet-stream"],
      },
      body: { type: "BINARY", base64Bytes: Buffer.from(bytes).toString("base64") },
    },
    priority: 10,
  }));
}
