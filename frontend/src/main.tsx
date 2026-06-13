import React, {
  FormEvent,
  useCallback,
  useEffect,
  useMemo,
  useRef,
  useState,
} from "react";
import { createRoot } from "react-dom/client";
import {
  Activity,
  ArrowDownRight,
  ArrowLeft,
  ArrowRight,
  CalendarDays,
  Check,
  CheckCircle2,
  ChevronDown,
  CircleHelp,
  Clock3,
  Compass,
  Copy,
  ExternalLink,
  Filter,
  Grid2X2,
  LogOut,
  Menu,
  Minus,
  Search,
  Ticket,
  UserRound,
  X,
} from "lucide-react";
import { Artwork } from "./art";
import "@fontsource/space-grotesk/600.css";
import "@fontsource/space-grotesk/700.css";
import "@fontsource/inter/400.css";
import "@fontsource/inter/500.css";
import "@fontsource/inter/600.css";
import "@fontsource/inter/700.css";
import "@fontsource/jetbrains-mono/400.css";
import "@fontsource/jetbrains-mono/500.css";
import "./style.css";

type EventStatus = "DRAFT" | "SCHEDULED" | "OPEN" | "CLOSED" | string;
type EventItem = {
  id: string;
  name: string;
  description?: string | null;
  location?: string | null;
  category?: string | null;
  artwork?: string | null;
  eventAt?: string | null;
  opensAt?: string | null;
  holdDurationSeconds?: number | null;
  capacity: number;
  heldCount?: number | null;
  bookedCount?: number | null;
  available?: number | null;
  status: EventStatus;
};
type Identity = { id: string; email: string; role: string };
type Reservation = {
  state: string;
  position?: number | null;
  holdId?: string | null;
  bookingId?: string | null;
  expiresAt?: string | null;
  serverTime?: string | null;
  queueAvailable?: boolean;
};
type Booking = {
  id: string;
  reference: string;
  eventId: string;
  eventName: string;
  eventAt?: string | null;
  location?: string | null;
  artwork?: string | null;
  confirmedAt?: string | null;
};
type Summary = {
  event: EventItem;
  waitingCount: number | null;
  queueAvailable: boolean;
  updatedAt?: string;
  recentActivity?: Array<{ type: string; occurredAt?: string }>;
};
class ApiError extends Error {
  status: number;
  code?: string;
  fieldErrors?: Record<string, string>;
  constructor(
    status: number,
    message: string,
    code?: string,
    fieldErrors?: Record<string, string>,
  ) {
    super(message);
    this.status = status;
    this.code = code;
    this.fieldErrors = fieldErrors;
  }
}
let csrf: { token: string; headerName: string } | null = null;
const idempotencyKeys = new Map<string, string>();
function holdIdempotencyKey(holdId: string) {
  const storageKey = `queuegate:hold:${holdId}:confirm`;
  const existing =
    idempotencyKeys.get(storageKey) || sessionStorageGet(storageKey);
  if (existing) return existing;
  const bytes = new Uint8Array(16);
  crypto.getRandomValues(bytes);
  bytes[6] = (bytes[6] & 0x0f) | 0x40;
  bytes[8] = (bytes[8] & 0x3f) | 0x80;
  const hex = [...bytes].map((b) => b.toString(16).padStart(2, "0")).join("");
  const key = `${hex.slice(0, 8)}-${hex.slice(8, 12)}-${hex.slice(12, 16)}-${hex.slice(16, 20)}-${hex.slice(20)}`;
  idempotencyKeys.set(storageKey, key);
  try {
    sessionStorage.setItem(storageKey, key);
  } catch {
    /* memory fallback keeps retries in this page */
  }
  return key;
}
function sessionStorageGet(key: string) {
  try {
    return sessionStorage.getItem(key);
  } catch {
    return null;
  }
}
function safeNext(value: string) {
  return value.startsWith("/") &&
    !value.startsWith("//") &&
    !value.includes("\\")
    ? value
    : "/";
}
function isOrganizerRoute(pathname: string) {
  return pathname === "/organizer" || pathname.startsWith("/organizer/");
}
async function request<T>(path: string, init: RequestInit = {}): Promise<T> {
  const method = (init.method || "GET").toUpperCase();
  const headers = new Headers(init.headers);
  if (init.body && !headers.has("Content-Type"))
    headers.set("Content-Type", "application/json");
  if (!["GET", "HEAD", "OPTIONS"].includes(method)) {
    if (!csrf)
      csrf = await fetch("/api/auth/csrf", { credentials: "same-origin" }).then(
        async (r) => {
          if (!r.ok)
            throw new ApiError(r.status, "Could not start a secure session.");
          return r.json();
        },
      );
    const token = csrf;
    if (!token) throw new ApiError(403, "Could not start a secure session.");
    headers.set(token.headerName, token.token);
  }
  const response = await fetch("/api" + path, {
    ...init,
    method,
    headers,
    credentials: "same-origin",
  });
  if (response.status === 204) return undefined as T;
  const body = await response.json().catch(() => null);
  if (!response.ok)
    throw new ApiError(
      response.status,
      body?.message || errorText(response.status),
      body?.code,
      body?.fieldErrors,
    );
  return body as T;
}
function errorText(status: number) {
  return status === 401
    ? "Sign in to continue."
    : status === 403
      ? "You do not have access to this action."
      : status === 404
        ? "This item could not be found."
        : status === 409
          ? "The reservation changed. Refreshing the latest status may help."
          : status === 429
            ? "Too many requests. Wait a moment and try again."
            : status >= 500
              ? "QueueGate is temporarily unavailable. Try again shortly."
              : "Something went wrong.";
}
function path() {
  return location.pathname;
}
function go(to: string, { replace = false } = {}) {
  if (location.pathname + location.search + location.hash === to) return;
  if (replace) history.replaceState({}, "", to);
  else history.pushState({}, "", to);
  window.dispatchEvent(new Event("popstate"));
  window.scrollTo(0, 0);
}
function Link({
  to,
  children,
  className = "",
  ...rest
}: {
  to: string;
  children: React.ReactNode;
  className?: string;
  [key: string]: any;
}) {
  return (
    <a
      href={to}
      className={className}
      {...rest}
      onClick={(e) => {
        rest.onClick?.(e);
        if (e.defaultPrevented) return;
        e.preventDefault();
        go(to);
      }}
    >
      {children}
    </a>
  );
}
function fmt(
  value?: string | null,
  opts: Intl.DateTimeFormatOptions = {
    dateStyle: "medium",
    timeStyle: "short",
  },
) {
  if (!value) return "Event date not set";
  const date = new Date(value);
  return Number.isNaN(+date)
    ? "Event date not set"
    : new Intl.DateTimeFormat(undefined, opts).format(date);
}
function Brand() {
  return (
    <Link to="/" className="brand">
      <span className="brand-mark" aria-hidden="true">
        <i />
        <i />
        <i />
      </span>
      <span>QueueGate</span>
    </Link>
  );
}
function Button({
  children,
  className,
  variant = "primary",
  ...props
}: React.ComponentPropsWithoutRef<"button"> & {
  variant?: "primary" | "secondary" | "quiet" | "danger";
}) {
  return (
    <button
      {...props}
      className={["button", variant, className].filter(Boolean).join(" ")}
    >
      {children}
    </button>
  );
}
function Notice({
  children,
  tone = "info",
}: {
  children: React.ReactNode;
  tone?: string;
}) {
  return (
    <div
      className={`notice ${tone}`}
      role={tone === "error" ? "alert" : "status"}
    >
      {children}
    </div>
  );
}
function Spinner() {
  return <span className="spinner" aria-label="Loading" />;
}
function Empty({
  title,
  detail,
  action,
}: {
  title: string;
  detail: string;
  action?: React.ReactNode;
}) {
  return (
    <div className="empty">
      <div className="empty-icon">
        <Ticket size={21} />
      </div>
      <h2>{title}</h2>
      <p>{detail}</p>
      {action}
    </div>
  );
}
function EventCard({ event }: { event: EventItem }) {
  return (
    <Link to={`/events/${encodeURIComponent(event.id)}`} className="event-card">
      <Artwork name={event.artwork} className="event-image" />
      <div className="event-card-info">
        <div className="row between">
          <span className={`state state-${event.status.toLowerCase()}`}>
            {stateLabel(event)}
          </span>
          {event.category && <span className="meta">{event.category}</span>}
        </div>
        <h3>{event.name}</h3>
        <p className="meta">
          {fmt(event.eventAt, { dateStyle: "medium" })} <span>·</span>{" "}
          {event.location || "Location not set"}
        </p>
      </div>
    </Link>
  );
}
function stateLabel(e: EventItem) {
  if (e.status === "DRAFT") return "Draft";
  if (e.status === "SCHEDULED") return "Opens soon";
  if (e.status === "CLOSED") return "Closed";
  if (e.available === 0) return "No availability";
  return "Open";
}
function useLocation() {
  const [loc, setLoc] = useState(path());
  useEffect(() => {
    const f = () => setLoc(path());
    addEventListener("popstate", f);
    return () => removeEventListener("popstate", f);
  }, []);
  return loc;
}
function useDialogAccessibility(open: boolean, close: () => void) {
  useEffect(() => {
    if (!open) return;
    const previous = document.activeElement as HTMLElement | null;
    const dialog = document.querySelector<HTMLElement>('[role="dialog"]');
    const controls = () =>
      dialog?.querySelectorAll<HTMLElement>(
        "button:not([disabled]),a[href],input:not([disabled]),select:not([disabled]),textarea:not([disabled])",
      );
    requestAnimationFrame(() => controls()?.[0]?.focus());
    const onKeyDown = (event: KeyboardEvent) => {
      if (event.key === "Escape") {
        event.preventDefault();
        close();
      }
      if (event.key === "Tab") {
        const items = controls();
        if (!items?.length) return;
        if (event.shiftKey && document.activeElement === items[0]) {
          event.preventDefault();
          items[items.length - 1].focus();
        } else if (
          !event.shiftKey &&
          document.activeElement === items[items.length - 1]
        ) {
          event.preventDefault();
          items[0].focus();
        }
      }
    };
    document.addEventListener("keydown", onKeyDown);
    return () => {
      document.removeEventListener("keydown", onKeyDown);
      previous?.focus();
    };
  }, [open, close]);
}
function useData<T>(loader: () => Promise<T>, deps: React.DependencyList) {
  const [data, setValue] = useState<T | null>(null),
    [loading, setLoading] = useState(true),
    [error, setError] = useState("");
  const sequence = useRef(0);
  const setData = useCallback((value: React.SetStateAction<T | null>) => {
    sequence.current += 1;
    setError("");
    setValue(value);
  }, []);
  const reload = useCallback(async () => {
    const requestNumber = ++sequence.current;
    setLoading(true);
    setError("");
    try {
      const result = await loader();
      if (sequence.current === requestNumber) setValue(result);
    } catch (e) {
      if (sequence.current === requestNumber)
        setError(e instanceof Error ? e.message : "Unable to load data");
    } finally {
      if (sequence.current === requestNumber) setLoading(false);
    }
  }, deps);
  useEffect(() => {
    reload();
  }, [reload]);
  return { data, setData, loading, error, reload };
}

function App() {
  const loc = useLocation();
  const [identity, setIdentity] = useState<Identity | null>(null);
  const [authLoading, setAuthLoading] = useState(true);
  const [toast, setToast] = useState("");
  const [search, setSearch] = useState("");
  useEffect(() => {
    request<Identity>("/auth/me")
      .then(setIdentity)
      .catch(() => setIdentity(null))
      .finally(() => setAuthLoading(false));
  }, []);
  useEffect(() => {
    if (!toast) return;
    const t = setTimeout(() => setToast(""), 3500);
    return () => clearTimeout(t);
  }, [toast]);
  const organizer = isOrganizerRoute(loc);
  const organizerAccount = identity?.role === "ORGANIZER";
  const reservationRoute =
    loc.startsWith("/events/") && loc.endsWith("/reservation");
  const participantRoute =
    reservationRoute || loc === "/tickets" || loc.startsWith("/tickets/");
  useEffect(() => {
    if (organizerAccount && participantRoute)
      go("/organizer", { replace: true });
  }, [organizerAccount, participantRoute]);
  async function signOut() {
    try {
      await request("/auth/logout", { method: "POST" });
      csrf = null;
      setIdentity(null);
      setToast("You are signed out.");
      if (organizer) go("/", { replace: true });
    } catch (e) {
      setToast(message(e));
    }
  }
  let view: React.ReactNode;
  if (participantRoute && (authLoading || organizerAccount))
    view = (
      <div className="page-loading">
        <Spinner />
      </div>
    );
  else if (loc === "/login" || loc === "/register")
    view = (
      <AuthPage
        mode={loc.slice(1) as "login" | "register"}
        setIdentity={setIdentity}
        notify={setToast}
      />
    );
  else if (loc.startsWith("/tickets/"))
    view = (
      <TicketDetailsPage
        id={decodeURIComponent(loc.split("/")[2] || "")}
        identity={identity}
      />
    );
  else if (loc === "/tickets")
    view = <TicketsPage identity={identity} notify={setToast} />;
  else if (loc === "/profile")
    view = (
      <ProfilePage
        identity={identity}
        loading={authLoading}
        signOut={signOut}
      />
    );
  else if (organizer)
    view = (
      <OrganizerApp
        loc={loc}
        identity={identity}
        loading={authLoading}
        notify={setToast}
        signOut={signOut}
      />
    );
  else if (loc === "/events")
    view = <SearchPage search={search} setSearch={setSearch} />;
  else if (reservationRoute)
    view = (
      <ReservationPage
        loc={loc}
        identity={identity}
        authLoading={authLoading}
        notify={setToast}
      />
    );
  else if (loc.startsWith("/events/"))
    view = (
      <EventPage
        key={loc}
        id={decodeURIComponent(loc.split("/")[2] || "")}
        identity={identity}
        authLoading={authLoading}
        notify={setToast}
      />
    );
  else view = <DiscoverPage search={search} setSearch={setSearch} />;
  return (
    <div className={organizer ? "app organizer-app" : "app"}>
      <a className="skip-link" href="#main">
        Skip to content
      </a>
      {organizer ? (
        <>{view}</>
      ) : (
        <>
          <PublicHeader identity={identity} active={loc} />
          <div className="public-view">{view}</div>
          <MobileTabs loc={loc} identity={identity} />
        </>
      )}
      {toast && (
        <div className="toast" role="status">
          {toast}
        </div>
      )}
    </div>
  );
}
function message(e: unknown) {
  return e instanceof Error ? e.message : "Something went wrong.";
}
function PublicHeader({
  identity,
  active,
}: {
  identity: Identity | null;
  active: string;
}) {
  const organizerAccount = identity?.role === "ORGANIZER";
  const accountPath = organizerAccount
    ? "/organizer"
    : identity
      ? "/profile"
      : "/login";
  return (
    <header className="public-header">
      <div className="header-inner">
        <Brand />
        <nav className="desktop-links" aria-label="Main navigation">
          <Link to="/" aria-current={active === "/" ? "page" : undefined}>
            Discover
          </Link>
          <Link
            to="/events"
            aria-current={active === "/events" ? "page" : undefined}
          >
            Events
          </Link>
          {!organizerAccount && <Link to="/tickets">My tickets</Link>}
        </nav>
        <Link to={accountPath} className="account-link">
          {identity ? (
            <>
              <UserRound size={17} />
              <span>
                {organizerAccount ? "Organizer dashboard" : "Account"}
              </span>
            </>
          ) : (
            <>
              Sign in <ArrowRight size={15} />
            </>
          )}
        </Link>
        <Link className="mobile-search" to="/events" aria-label="Search events">
          <Search size={19} />
        </Link>
      </div>
    </header>
  );
}
function MobileTabs({
  loc,
  identity,
}: {
  loc: string;
  identity: Identity | null;
}) {
  if (loc.startsWith("/events/") || loc === "/login" || loc === "/register")
    return null;
  const organizerAccount = identity?.role === "ORGANIZER";
  const accountPath = organizerAccount
    ? "/organizer"
    : identity
      ? "/profile"
      : "/login";
  return (
    <nav className="mobile-tabs" aria-label="Main navigation">
      <Link to="/" className={loc === "/" ? "selected" : ""}>
        <Compass />
        <span>Discover</span>
      </Link>
      <Link to="/events" className={loc === "/events" ? "selected" : ""}>
        <Search />
        <span>Search</span>
      </Link>
      {!organizerAccount && (
        <Link to="/tickets" className={loc === "/tickets" ? "selected" : ""}>
          <Ticket />
          <span>Tickets</span>
        </Link>
      )}
      <Link to={accountPath} className={loc === "/profile" ? "selected" : ""}>
        <UserRound />
        <span>{organizerAccount ? "Organizer" : "Profile"}</span>
      </Link>
    </nav>
  );
}
function DiscoverPage({
  search,
  setSearch,
}: {
  search: string;
  setSearch: (s: string) => void;
}) {
  const { data, loading, error, reload } = useData(
    () => request<EventItem[]>("/events"),
    [],
  );
  const items = Array.isArray(data) ? data : [];
  const featured =
    items.find((e) => e.status === "OPEN") ||
    items.find((e) => e.status === "SCHEDULED") ||
    items[0];
  return (
    <>
      <main id="main">
        <section className="hero" data-enter>
          <Artwork
            name={featured?.artwork || "afterhours"}
            className="hero-art"
          />
          <div className="hero-shade" />
          <div className="hero-content wrap">
            <span className="eyebrow">QueueGate · Live experiences</span>
            <h1>{featured?.name || "A place in the room."}</h1>
            <p>
              {featured
                ? `${fmt(featured.eventAt, { dateStyle: "long" })} · ${featured.location || "Location not set"}`
                : "A clear path to limited events, from the first place in line to your confirmed ticket."}
            </p>
            <div className="hero-actions">
              {featured ? (
                <Link
                  className="button primary"
                  to={`/events/${encodeURIComponent(featured.id)}`}
                >
                  Explore event <ArrowRight size={17} />
                </Link>
              ) : (
                <Link className="button primary" to="/events">
                  Find an event <ArrowRight size={17} />
                </Link>
              )}
            </div>
            <form
              className="hero-search glass"
              onSubmit={(e) => {
                e.preventDefault();
                go(`/events?q=${encodeURIComponent(search)}`);
              }}
            >
              <label htmlFor="hero-q">
                <Search size={17} />
                <span className="hero-search-label">Search</span>
                <input
                  id="hero-q"
                  placeholder="Events, artists, places"
                  value={search}
                  onChange={(e) => setSearch(e.target.value)}
                />
              </label>
              <span className="search-rule" />
              <button type="submit" aria-label="Search events">
                <ArrowRight />
              </button>
            </form>
          </div>
        </section>
        <section className="content-section wrap">
          <div className="section-title">
            <div>
              <span className="eyebrow">The calendar</span>
              <h2>Coming up.</h2>
            </div>
            <Link className="text-link" to="/events">
              Browse events <ArrowRight size={16} />
            </Link>
          </div>
          {loading ? (
            <div className="card-grid">
              {[1, 2, 3].map((i) => (
                <div className="skeleton-card" key={i}>
                  <div />
                  <span />
                  <span />
                </div>
              ))}
            </div>
          ) : error ? (
            <Notice tone="error">
              {error}{" "}
              <button className="inline-button" onClick={reload}>
                Try again
              </button>
            </Notice>
          ) : items.length ? (
            <div className="card-grid">
              {items.slice(0, 6).map((e) => (
                <EventCard event={e} key={e.id} />
              ))}
            </div>
          ) : (
            <Empty
              title="Nothing on the calendar yet"
              detail="Published events will appear here once organizers open registration."
              action={
                <Link className="button secondary" to="/events">
                  Search events
                </Link>
              }
            />
          )}
        </section>
      </main>
      <Footer />
    </>
  );
}

function SearchPage({
  search,
  setSearch,
}: {
  search: string;
  setSearch: (s: string) => void;
}) {
  const query = new URLSearchParams(location.search).get("q") || "";
  const [input, setInput] = useState(query);
  const [category, setCategory] = useState("All events");
  const { data, loading, error, reload } = useData(
    () => request<EventItem[]>("/events"),
    [],
  );
  const list = (Array.isArray(data) ? data : []).filter(
    (e) =>
      (!input ||
        `${e.name} ${e.location || ""} ${e.category || ""}`
          .toLowerCase()
          .includes(input.toLowerCase())) &&
      (category === "All events" || e.category === category),
  );
  const cats = [
    "All events",
    ...new Set(
      (data || []).map((e) => e.category).filter((v): v is string => !!v),
    ),
  ];
  return (
    <main className="search-page wrap" id="main">
      <div className="page-intro">
        <span className="eyebrow">Find your next night out</span>
        <h1>Discover.</h1>
        <p>Search the events that bring people together.</p>
      </div>
      <form
        className="search-form"
        onSubmit={(e) => {
          e.preventDefault();
          setSearch(input);
          history.replaceState(
            {},
            "",
            `/events?q=${encodeURIComponent(input)}`,
          );
        }}
      >
        <Search />
        <input
          aria-label="Search events, artists or places"
          placeholder="Search events, artists or places"
          value={input}
          onChange={(e) => setInput(e.target.value)}
        />
        <Button type="submit">
          Search <ArrowRight size={16} />
        </Button>
      </form>
      <div className="filter-row" aria-label="Filter by category">
        {cats.map((c) => (
          <button
            key={c}
            className={`filter-chip ${category === c ? "active" : ""}`}
            onClick={() => setCategory(c)}
          >
            {c}
          </button>
        ))}
      </div>
      <div className="results-head">
        <h2>Events</h2>
        <span className="meta">
          {loading
            ? "Loading"
            : error
              ? "Unavailable"
              : `${list.length} ${list.length === 1 ? "event" : "events"}`}
        </span>
      </div>
      {loading ? (
        <div className="card-grid">
          {[1, 2, 3, 4].map((i) => (
            <div className="skeleton-card" key={i}>
              <div />
              <span />
              <span />
            </div>
          ))}
        </div>
      ) : error ? (
        <Notice tone="error">
          {error}{" "}
          <button className="inline-button" onClick={reload}>
            Try again
          </button>
        </Notice>
      ) : list.length ? (
        <div className="card-grid">
          {list.map((e) => (
            <EventCard key={e.id} event={e} />
          ))}
        </div>
      ) : (
        <Empty
          title="No events match"
          detail="Try a different name or remove a category filter."
          action={
            <button
              className="button secondary"
              onClick={() => {
                setInput("");
                setCategory("All events");
                setSearch("");
              }}
            >
              Clear filters
            </button>
          }
        />
      )}
      <Footer />
    </main>
  );
}
function Footer() {
  return (
    <footer className="footer wrap">
      <Brand />
      <span>Made for the moments that fill a room.</span>
    </footer>
  );
}

function EventPage({
  id,
  identity,
  authLoading,
  notify,
}: {
  id: string;
  identity: Identity | null;
  authLoading: boolean;
  notify: (s: string) => void;
}) {
  const {
    data: event,
    loading,
    error,
    reload,
  } = useData(
    () => request<EventItem>(`/events/${encodeURIComponent(id)}`),
    [id],
  );
  const [busy, setBusy] = useState(false);
  const participantId = identity?.role === "PARTICIPANT" ? identity.id : null;
  const organizerId = identity?.role === "ORGANIZER" ? identity.id : null;
  const { data: reservation } = useData<Reservation | null>(
    () =>
      participantId && event?.id === id
        ? request<Reservation>(`/events/${encodeURIComponent(id)}/me`)
        : Promise.resolve(null),
    [participantId, id, event?.id],
  );
  const { data: ownedEvent } = useData<EventItem | null>(
    () =>
      organizerId && event?.id === id
        ? request<EventItem>(`/organizer/events/${encodeURIComponent(id)}`)
        : Promise.resolve(null),
    [organizerId, id, event?.id],
  );
  if (loading)
    return (
      <div className="page-loading">
        <Spinner />
        <span>Loading event</span>
      </div>
    );
  if (error || !event)
    return (
      <section className="wrap page-error">
        <Empty
          title="Event unavailable"
          detail={error || "This event could not be found."}
          action={
            <Button variant="secondary" onClick={reload}>
              Try again
            </Button>
          }
        />
      </section>
    );
  const already =
    participantId &&
    reservation &&
    ["WAITING", "ADMITTED", "BOOKED"].includes(reservation.state);
  const canManageEvent = organizerId && ownedEvent?.id === id;
  const organizerDestination = canManageEvent
    ? `/organizer/events/${encodeURIComponent(id)}`
    : "/organizer";
  const organizerLabel = canManageEvent
    ? "Manage event"
    : "Organizer dashboard";
  const state =
    event.status === "OPEN"
      ? event.available === 0
        ? "SOLD_OUT"
        : "OPEN"
      : event.status;
  async function join() {
    if (!identity) {
      go(
        `/login?next=${encodeURIComponent(`/events/${encodeURIComponent(id)}/reservation`)}`,
      );
      return;
    }
    setBusy(true);
    try {
      await request<Reservation>(`/events/${encodeURIComponent(id)}/queue`, {
        method: "POST",
      });
      go(`/events/${encodeURIComponent(id)}/reservation`);
    } catch (e) {
      if (e instanceof ApiError && e.status === 401)
        go(
          `/login?next=${encodeURIComponent(`/events/${encodeURIComponent(id)}/reservation`)}`,
        );
      else notify(message(e));
    } finally {
      setBusy(false);
    }
  }
  const canJoin = state === "OPEN";
  return (
    <>
      <section className="detail-hero">
        <Artwork name={event.artwork} className="detail-art" />
        <div className="detail-shade" />
        <div className="detail-heading wrap">
          <Link to="/events" className="back-link">
            <ArrowLeft size={16} /> All events
          </Link>
          <span className={`state state-${state.toLowerCase()}`}>
            {stateLabel(event)}
          </span>
          <h1>{event.name}</h1>
          <div className="detail-meta-line">
            <span>
              <CalendarDays size={16} />
              {fmt(event.eventAt, { dateStyle: "full" })}
            </span>
            <span>
              <Activity size={16} />
              {event.location || "Location not set"}
            </span>
            {event.category && <span>{event.category}</span>}
          </div>
        </div>
      </section>
      <main className="detail-layout wrap" id="main">
        <section className="detail-copy">
          <span className="eyebrow">About the event</span>
          <h2>
            {event.description || "A live experience, made to be shared."}
          </h2>
          <p className="detail-note">
            General admission · One ticket per participant
          </p>
        </section>
        {organizerId ? (
          <aside className="booking-panel">
            <span className="eyebrow">Organizer account</span>
            <h2>{canManageEvent ? "Your event" : "Manage your events"}</h2>
            <p className="fine-print">
              {canManageEvent
                ? "View inventory and manage reservations for this event."
                : "Find and manage your events in the organizer dashboard."}
            </p>
            <Link className="button primary full" to={organizerDestination}>
              {organizerLabel} <ArrowRight size={17} />
            </Link>
          </aside>
        ) : (
          <aside className="booking-panel">
            <span className="eyebrow">Your reservation</span>
            <h2>General admission</h2>
            <div className="price">Free</div>
            <div className="availability">
              <span>Capacity</span>
              <b>{event.capacity}</b>
            </div>
            {event.available != null && (
              <div className="availability">
                <span>Approx. available</span>
                <b>{event.available}</b>
              </div>
            )}
            <div className="fine-print">
              Availability can change while reservations are being confirmed.
            </div>
            {already ? (
              <Link
                className="button primary full"
                to={`/events/${encodeURIComponent(id)}/reservation`}
              >
                Resume reservation <ArrowRight size={17} />
              </Link>
            ) : state === "SCHEDULED" ? (
              <Button disabled className="full">
                Opens{" "}
                {fmt(event.opensAt, {
                  dateStyle: "medium",
                  timeStyle: "short",
                })}
              </Button>
            ) : state === "CLOSED" ? (
              <Button disabled className="full">
                Reservations closed
              </Button>
            ) : state === "SOLD_OUT" ? (
              <Button variant="secondary" className="full" onClick={reload}>
                Refresh availability
              </Button>
            ) : (
              <Button
                className="full"
                disabled={authLoading || busy}
                onClick={join}
              >
                {busy ? <Spinner /> : "Join waiting room"}{" "}
                {!busy && <ArrowRight size={17} />}
              </Button>
            )}
            <p className="policy">
              Joining the waiting room does not guarantee a reservation.
            </p>
          </aside>
        )}
      </main>
      <Footer />
      <div className="mobile-bookbar">
        <div>
          <small>
            {organizerId ? "Organizer account" : "General admission"}
          </small>
          <b>
            {organizerId
              ? canManageEvent
                ? "Your event"
                : "Your events"
              : "Free"}
          </b>
        </div>
        {organizerId ? (
          <Link className="button primary" to={organizerDestination}>
            {organizerLabel} <ArrowRight size={16} />
          </Link>
        ) : already ? (
          <Link
            className="button primary"
            to={`/events/${encodeURIComponent(id)}/reservation`}
          >
            Resume <ArrowRight size={16} />
          </Link>
        ) : (
          <Button disabled={!canJoin || authLoading || busy} onClick={join}>
            {busy ? <Spinner /> : canJoin ? "Join queue" : "Unavailable"}
            {!busy && canJoin && <ArrowRight size={16} />}
          </Button>
        )}
      </div>
    </>
  );
}

function AuthPage({
  mode,
  setIdentity,
  notify,
}: {
  mode: "login" | "register";
  setIdentity: (i: Identity | null) => void;
  notify: (s: string) => void;
}) {
  const register = mode === "register";
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState("");
  const [show, setShow] = useState(false);
  const [fieldErrors, setFieldErrors] = useState<Record<string, string>>({});
  const next = safeNext(
    new URLSearchParams(location.search).get("next") || "/",
  );
  const organizerDestination = isOrganizerRoute(next.split(/[?#]/, 1)[0]);
  async function submit(e: FormEvent<HTMLFormElement>) {
    e.preventDefault();
    setError("");
    setFieldErrors({});
    setBusy(true);
    const fd = new FormData(e.currentTarget);
    try {
      const result = await request<Identity>(
        `/auth/${register ? "register" : "login"}`,
        {
          method: "POST",
          body: JSON.stringify({
            email: fd.get("email"),
            password: fd.get("password"),
          }),
        },
      );
      csrf = null;
      await request("/auth/csrf").then((v) => {
        csrf = v as any;
      });
      setIdentity(result);
      go(
        result.role === "ORGANIZER" && !organizerDestination
          ? "/organizer"
          : next,
        {
          replace: true,
        },
      );
    } catch (e) {
      if (e instanceof ApiError) {
        setError(e.message);
        setFieldErrors(e.fieldErrors || {});
      } else setError(message(e));
    } finally {
      setBusy(false);
    }
  }
  return (
    <main className="auth-page" id="main">
      <div className="auth-art">
        <Artwork name="afterhours" />
        <div className="auth-art-copy">
          <Brand />
          <p>Make room for a good night.</p>
        </div>
      </div>
      <section className="auth-form-wrap">
        <Link to="/" className="back-link">
          <ArrowLeft size={16} /> Back to events
        </Link>
        <form className="auth-form" onSubmit={submit}>
          <span className="eyebrow">Your QueueGate account</span>
          <h1>{register ? "Create your account" : "Welcome back."}</h1>
          <p className="muted">
            {register
              ? "Create a participant account to join waiting rooms and reserve tickets."
              : organizerDestination
                ? "Sign in with your organizer account to manage events."
                : "Sign in to reserve tickets or manage your events."}
          </p>
          {error && <Notice tone="error">{error}</Notice>}
          <label className="field">
            Email address
            <input
              name="email"
              type="email"
              required
              autoComplete="email"
              aria-invalid={!!fieldErrors.email}
              aria-describedby={fieldErrors.email ? "email-error" : undefined}
            />
            {fieldErrors.email && (
              <small id="email-error" className="field-error">
                {fieldErrors.email}
              </small>
            )}
          </label>
          <label className="field">
            Password
            <div className="password-input">
              <input
                name="password"
                type={show ? "text" : "password"}
                required
                minLength={8}
                autoComplete={register ? "new-password" : "current-password"}
                aria-invalid={!!fieldErrors.password}
              />
              <button
                type="button"
                className="password-toggle"
                onClick={() => setShow(!show)}
                aria-label={show ? "Hide password" : "Show password"}
              >
                {show ? <X size={17} /> : <CircleHelp size={17} />}
              </button>
            </div>
            {fieldErrors.password && (
              <small className="field-error">{fieldErrors.password}</small>
            )}
          </label>
          <Button type="submit" disabled={busy} className="full">
            {busy ? <Spinner /> : register ? "Create account" : "Sign in"}
            {!busy && <ArrowRight size={17} />}
          </Button>
          <p className="auth-switch">
            {register ? "Already have an account?" : "New to QueueGate?"}{" "}
            <Link to={`${register ? "login" : "register"}${location.search}`}>
              {register ? "Sign in" : "Create an account"}
            </Link>
          </p>
          <p className="fine-print">
            Your password is used only to sign in to your QueueGate account.
          </p>
        </form>
      </section>
    </main>
  );
}

function ReservationPage({
  loc,
  identity,
  authLoading,
  notify,
}: {
  loc: string;
  identity: Identity | null;
  authLoading: boolean;
  notify: (s: string) => void;
}) {
  const id = decodeURIComponent(loc.split("/")[2] || "");
  const { data: event, loading: eventLoading } = useData(
    () => request<EventItem>(`/events/${encodeURIComponent(id)}`),
    [id],
  );
  const {
    data: snapshot,
    loading,
    error,
    reload,
    setData,
  } = useData<Reservation | null>(
    () =>
      identity
        ? request<Reservation>(`/events/${encodeURIComponent(id)}/me`)
        : Promise.resolve(null),
    [id, identity?.id],
  );
  const [now, setNow] = useState(Date.now());
  const [busy, setBusy] = useState(false);
  const [connected, setConnected] = useState(true);
  const [checkingConfirmation, setCheckingConfirmation] = useState(false);
  const [confirmOpen, setConfirmOpen] = useState(false);
  const snapshotRequestSequence = useRef(0);
  useDialogAccessibility(confirmOpen, () => setConfirmOpen(false));
  useEffect(() => {
    if (!identity && !authLoading)
      go(
        `/login?next=${encodeURIComponent(`/events/${encodeURIComponent(id)}/reservation`)}`,
      );
  }, [identity, authLoading, id]);
  const refresh = useCallback(async () => {
    const requestNumber = ++snapshotRequestSequence.current;
    try {
      const latest = await request<Reservation>(
        `/events/${encodeURIComponent(id)}/me`,
      );
      if (requestNumber !== snapshotRequestSequence.current) return;
      setData(latest);
      if (latest.state !== "ADMITTED") setCheckingConfirmation(false);
      setConnected(true);
    } catch {
      if (requestNumber !== snapshotRequestSequence.current) return;
      setConnected(false);
    }
  }, [id]);
  const [joinAttempted, setJoinAttempted] = useState(false);
  useEffect(() => {
    if (
      !identity ||
      !event ||
      !snapshot ||
      snapshot.state !== "NONE" ||
      joinAttempted
    )
      return;
    setJoinAttempted(true);
    request<Reservation>(`/events/${encodeURIComponent(id)}/queue`, {
      method: "POST",
    })
      .then(setData)
      .catch((e) => notify(message(e)));
  }, [
    identity,
    event?.id,
    snapshot?.state,
    joinAttempted,
    id,
    setData,
    notify,
  ]);
  useEffect(() => {
    if (!identity) return;
    let es: EventSource | null = null;
    let fallback: ReturnType<typeof setInterval> | null = null;
    const start = () => {
      try {
        es = new EventSource(
          `/api/events/${encodeURIComponent(id)}/me/events`,
          { withCredentials: true },
        );
        es.addEventListener("status", () => refresh());
        es.addEventListener("heartbeat", () => setConnected(true));
        es.onopen = () => {
          setConnected(true);
          if (fallback) clearInterval(fallback);
          fallback = null;
        };
        es.onerror = () => {
          setConnected(false);
          if (!fallback) fallback = setInterval(refresh, 5000);
        };
      } catch {
        fallback = setInterval(refresh, 5000);
      }
    };
    start();
    const snapshotTimer = setInterval(refresh, 20000);
    const timer = setInterval(() => setNow(Date.now()), 1000);
    return () => {
      es?.close();
      if (fallback) clearInterval(fallback);
      clearInterval(snapshotTimer);
      clearInterval(timer);
    };
  }, [identity, id, refresh]);
  const state = snapshot?.state || "UNAVAILABLE";
  const expires = snapshot?.expiresAt
    ? new Date(snapshot.expiresAt).getTime()
    : 0;
  const [serverOffset, setServerOffset] = useState(0);
  useEffect(() => {
    if (!snapshot?.serverTime) return;
    const serverTime = new Date(snapshot.serverTime).getTime();
    if (Number.isFinite(serverTime)) setServerOffset(serverTime - Date.now());
  }, [snapshot?.serverTime]);
  const secs = expires
    ? Math.max(0, Math.ceil((expires - (now + serverOffset)) / 1000))
    : 0;
  const canConfirm = state === "ADMITTED" && secs > 0 && connected;
  const ended = ["NONE", "CANCELLED", "LEFT"].includes(state);
  async function reconcile() {
    await refresh();
  }
  async function confirm() {
    if (!snapshot?.holdId || !canConfirm) return;
    setBusy(true);
    setCheckingConfirmation(true);
    const controller = new AbortController();
    const timeout = setTimeout(() => controller.abort(), 12000);
    try {
      const booking = await request<Booking>(
        `/holds/${encodeURIComponent(snapshot.holdId)}/confirm`,
        {
          method: "POST",
          headers: { "Idempotency-Key": holdIdempotencyKey(snapshot.holdId) },
          signal: controller.signal,
        },
      );
      snapshotRequestSequence.current += 1;
      setData({ ...snapshot, state: "BOOKED", bookingId: booking.id });
      setCheckingConfirmation(false);
    } catch {
      notify(
        "Confirmation response was unclear. Checking your reservation status.",
      );
      snapshotRequestSequence.current += 1;
      await refresh();
    } finally {
      clearTimeout(timeout);
      setBusy(false);
      setConfirmOpen(false);
    }
  }
  async function cancel() {
    if (!snapshot?.holdId) return;
    setBusy(true);
    snapshotRequestSequence.current += 1;
    try {
      await request(`/holds/${encodeURIComponent(snapshot.holdId)}/cancel`, {
        method: "POST",
      });
      await refresh();
    } catch (e) {
      notify(message(e));
      await refresh();
    } finally {
      setBusy(false);
    }
  }
  async function leave() {
    setBusy(true);
    snapshotRequestSequence.current += 1;
    try {
      await request(`/events/${encodeURIComponent(id)}/queue`, {
        method: "DELETE",
      });
      go(`/events/${encodeURIComponent(id)}`);
    } catch (e) {
      notify(message(e));
      await refresh();
    } finally {
      setBusy(false);
      setConfirmOpen(false);
    }
  }
  if (eventLoading || loading)
    return (
      <div className="page-loading">
        <Spinner />
        <span>Restoring your reservation</span>
      </div>
    );
  if (!identity) return null;
  if (!event || error)
    return (
      <section className="wrap page-error">
        <Notice tone="error">
          {error || "Event unavailable"}{" "}
          <button className="inline-button" onClick={reconcile}>
            Reconnect
          </button>
        </Notice>
      </section>
    );
  const isQueue = state === "WAITING",
    isHold = state === "ADMITTED",
    isBooked = state === "BOOKED",
    expired = state === "EXPIRED",
    problem = ["UNAVAILABLE", "CLOSED", "SOLD_OUT"].includes(state);
  return (
    <main
      className={`reservation-page ${isHold ? "hold-active" : ""}`}
      id="main"
    >
      <section className="reservation-art">
        <Artwork name={event.artwork} />
        <div className="reservation-art-overlay" />
        <div className="reservation-event">
          <Link to={`/events/${encodeURIComponent(id)}`} className="back-link">
            <ArrowLeft size={16} /> Event
          </Link>
          <span className="eyebrow">Your experience</span>
          <h1>{event.name}</h1>
          <p>
            {fmt(event.eventAt, { dateStyle: "long" })} ·{" "}
            {event.location || "Location not set"}
          </p>
        </div>
      </section>
      <section className="reservation-main">
        <div className="reservation-top">
          <span className={`connection ${connected ? "online" : "offline"}`}>
            <i />
            {connected ? "Connected" : "Reconnecting"}
          </span>
          <button
            className="icon-button"
            onClick={reconcile}
            aria-label="Refresh reservation"
          >
            <Activity size={18} />
          </button>
        </div>
        {!isBooked && !isHold && !isQueue && !expired && !problem && !ended && (
          <ReservationMessage
            title="Reservation status"
            text="We could not read your current reservation state."
          />
        )}
        {isQueue && (
          <>
            <span className="eyebrow">Waiting room</span>
            <h2>You’re in line.</h2>
            <p className="muted">
              Your approximate position updates as admission progresses.
            </p>
            <div className="pass">
              <div className="pass-top">
                <span className="status-label">Waiting</span>
                <span className="ticket-count">One ticket</span>
              </div>
              <div className="pass-divider" />
              <span className="eyebrow">Approximate queue position</span>
              <div className="queue-position">{snapshot?.position ?? "—"}</div>
              <p className="fine-print">
                Position can change. Queue position is not an estimated wait
                time.
              </p>
            </div>
            <Button
              variant="danger"
              disabled={busy}
              onClick={() => setConfirmOpen(true)}
            >
              Leave waiting room
            </Button>
          </>
        )}
        {isHold && (
          <>
            <span className="eyebrow">Your turn</span>
            <h2>One ticket is held for you.</h2>
            <p className="muted">
              Confirm before the server deadline to keep your reservation.
            </p>
            <div className="pass hold-pass">
              <div className="pass-top">
                <span className="status-label lime">Reservation pass</span>
                <span className="ticket-count">× 1</span>
              </div>
              <div className="pass-event">
                <strong>{event.name}</strong>
                <small>
                  {fmt(event.eventAt, { dateStyle: "medium" })} · General
                  admission
                </small>
              </div>
              <div className="pass-divider" />
              <span className="eyebrow">Time remaining</span>
              <div
                className="countdown"
                aria-label={`${Math.floor(secs / 60)} minutes ${secs % 60} seconds remaining`}
              >
                {String(Math.floor(secs / 60)).padStart(2, "0")}:
                {String(secs % 60).padStart(2, "0")}
              </div>
              <small className="fine-print">
                Hold expires{" "}
                {fmt(snapshot?.expiresAt, {
                  dateStyle: "medium",
                  timeStyle: "short",
                })}
              </small>
            </div>
            {!connected && (
              <Notice tone="warning">
                Reconnect to confirm the latest hold status.
              </Notice>
            )}
            {checkingConfirmation && (
              <Notice tone="warning">
                Checking whether your booking was confirmed. Keep this page
                open; you can retry safely if the hold remains active.
              </Notice>
            )}
            {secs === 0 && (
              <Notice tone="warning">
                The hold deadline has passed. Checking the latest status.
              </Notice>
            )}
            <Button
              disabled={!canConfirm || busy}
              onClick={() => setConfirmOpen(true)}
            >
              {busy ? <Spinner /> : "Confirm reservation"}
              {!busy && <ArrowRight size={17} />}
            </Button>
            <Button variant="quiet" disabled={busy} onClick={cancel}>
              Cancel reservation
            </Button>
          </>
        )}
        {isBooked && (
          <>
            <div className="success-mark">
              <Check size={25} />
            </div>
            <span className="eyebrow">Confirmed</span>
            <h2>You’re going.</h2>
            <p className="muted">Your booking is confirmed by QueueGate.</p>
            <BookingReceipt id={snapshot?.bookingId} event={event} />
          </>
        )}
        {expired && (
          <ReservationMessage
            title="Hold expired."
            text="The reservation deadline has passed. Refresh to check the latest event status."
            action={
              <Button variant="secondary" onClick={reconcile}>
                Check status <Activity size={16} />
              </Button>
            }
          />
        )}
        {problem && (
          <ReservationMessage
            title={
              state === "CLOSED"
                ? "Reservations are closed"
                : state === "SOLD_OUT"
                  ? "No availability right now"
                  : "Status unavailable"
            }
            text={
              state === "UNAVAILABLE"
                ? "We could not retrieve the current queue status. Reconnect before relying on an earlier state."
                : "This event cannot accept a new reservation right now."
            }
            action={
              <Button variant="secondary" onClick={reconcile}>
                Reconnect <Activity size={16} />
              </Button>
            }
          />
        )}
        {ended && (
          <ReservationMessage
            title={
              state === "CANCELLED"
                ? "Reservation released."
                : state === "LEFT"
                  ? "You left the waiting room."
                  : "No active reservation."
            }
            text="Return to the event page to check availability or join the waiting room again."
            action={
              <Link
                className="button secondary"
                to={`/events/${encodeURIComponent(id)}`}
              >
                Return to event <ArrowRight size={16} />
              </Link>
            }
          />
        )}
        {!connected && (
          <Notice tone="warning">
            The last known state may be stale. Reconnect before acting on it.
          </Notice>
        )}
      </section>
      {confirmOpen && (
        <div
          className="modal-backdrop"
          role="presentation"
          onMouseDown={(e) => {
            if (e.target === e.currentTarget) setConfirmOpen(false);
          }}
        >
          <section
            className="dialog"
            role="dialog"
            aria-modal="true"
            aria-labelledby="dialog-title"
          >
            <h2 id="dialog-title">
              {isQueue
                ? "Leave the waiting room?"
                : isHold
                  ? "Cancel this reservation?"
                  : "Confirm action"}
            </h2>
            <p>
              {isQueue
                ? "Leaving releases your place in line. You can rejoin if reservations remain available."
                : "This action cannot be undone."}
            </p>
            <div className="dialog-actions">
              <Button variant="secondary" onClick={() => setConfirmOpen(false)}>
                Keep my place
              </Button>
              <Button
                variant="danger"
                disabled={busy}
                onClick={isQueue ? leave : confirm}
              >
                {isQueue ? "Leave queue" : "Confirm reservation"}
              </Button>
            </div>
          </section>
        </div>
      )}
    </main>
  );
}
function ReservationMessage({
  title,
  text,
  action,
}: {
  title: string;
  text: string;
  action?: React.ReactNode;
}) {
  return (
    <div className="reservation-message">
      <div className="empty-icon">
        <Clock3 />
      </div>
      <h2>{title}</h2>
      <p>{text}</p>
      {action}
    </div>
  );
}
function BookingReceipt({
  id,
  event,
}: {
  id?: string | null;
  event: EventItem;
}) {
  const [booking, setBooking] = useState<Booking | null>(null);
  const [error, setError] = useState("");
  useEffect(() => {
    if (id)
      request<Booking>(`/bookings/${encodeURIComponent(id)}`)
        .then(setBooking)
        .catch((e) => setError(message(e)));
  }, [id]);
  const copy = () => {
    if (!booking?.reference) return;
    navigator.clipboard?.writeText(booking.reference).catch(() => {});
  };
  return (
    <div className="pass receipt">
      <div className="receipt-art">
        <Artwork name={event.artwork} />
      </div>
      <div className="pass-top">
        <span className="status-label success-text">
          <CheckCircle2 size={15} /> Confirmed booking
        </span>
        <span className="ticket-count">One ticket</span>
      </div>
      <h3>{booking?.eventName || event.name}</h3>
      <p className="meta">
        {fmt(booking?.eventAt || event.eventAt)} ·{" "}
        {booking?.location || event.location || "Location not set"}
      </p>
      <div className="pass-divider" />
      <span className="eyebrow">Booking reference</span>
      {booking ? (
        <div className="reference-row">
          <b className="reference">{booking.reference}</b>
          <button
            className="icon-button"
            onClick={copy}
            aria-label="Copy booking reference"
          >
            <Copy size={17} />
          </button>
        </div>
      ) : (
        <small className={error ? "field-error" : "muted"}>
          {error || "Retrieving booking reference…"}
        </small>
      )}
    </div>
  );
}

function TicketsPage({
  identity,
  notify,
}: {
  identity: Identity | null;
  notify: (s: string) => void;
}) {
  const [tab, setTab] = useState("Upcoming");
  const { data, loading, error, reload } = useData(
    () => request<Booking[]>("/me/bookings"),
    [],
  );
  const rows = Array.isArray(data) ? data : [];
  const filtered = rows.filter((b) =>
    tab === "Upcoming"
      ? !b.eventAt || new Date(b.eventAt) >= new Date()
      : !!b.eventAt && new Date(b.eventAt) < new Date(),
  );
  if (!identity)
    return (
      <main className="wrap tickets-page" id="main">
        <Empty
          title="Your tickets live here"
          detail="Sign in to see bookings linked to your account."
          action={
            <Link to="/login?next=%2Ftickets" className="button primary">
              Sign in <ArrowRight size={16} />
            </Link>
          }
        />
      </main>
    );
  return (
    <main className="wrap tickets-page" id="main">
      <div className="page-intro">
        <span className="eyebrow">Your experiences</span>
        <h1>My tickets.</h1>
        <p>Your confirmed reservations, together in one place.</p>
      </div>
      <div className="tab-switch" role="tablist" aria-label="Ticket dates">
        {["Upcoming", "Past events"].map((t) => (
          <button
            role="tab"
            aria-selected={tab === t}
            className={tab === t ? "active" : ""}
            key={t}
            onClick={() => setTab(t)}
          >
            {t}
          </button>
        ))}
      </div>
      {loading ? (
        <div className="card-grid">
          {[1, 2].map((i) => (
            <div className="skeleton-card" key={i}>
              <div />
              <span />
              <span />
            </div>
          ))}
        </div>
      ) : error ? (
        <Notice tone="error">
          {error}{" "}
          <button className="inline-button" onClick={reload}>
            Try again
          </button>
        </Notice>
      ) : filtered.length ? (
        <div className="ticket-grid">
          {filtered.map((b) => (
            <BookingCard key={b.id} booking={b} notify={notify} />
          ))}
        </div>
      ) : (
        <Empty
          title={
            tab === "Upcoming" ? "Your next night awaits." : "No past tickets"
          }
          detail={
            tab === "Upcoming"
              ? "Confirmed bookings will appear here. Find an event to get started."
              : "Your past event bookings will appear here."
          }
          action={
            <Link to="/events" className="button secondary">
              Explore events <ArrowRight size={16} />
            </Link>
          }
        />
      )}
    </main>
  );
}
function BookingCard({
  booking,
  notify,
}: {
  booking: Booking;
  notify: (s: string) => void;
}) {
  const [busy, setBusy] = useState(false);
  return (
    <article className="booking-card">
      <Artwork name={booking.artwork} className="booking-card-art" />
      <div className="booking-card-body">
        <span className="status-label success-text">
          <CheckCircle2 size={15} /> Confirmed
        </span>
        <h2>{booking.eventName}</h2>
        <p className="meta">
          {fmt(booking.eventAt)} · {booking.location || "Location not set"}
        </p>
        <div className="pass-divider" />
        <span className="eyebrow">Booking reference</span>
        <div className="reference-row">
          <strong className="reference">{booking.reference}</strong>
          <button
            className="icon-button"
            onClick={() =>
              navigator.clipboard
                ?.writeText(booking.reference)
                .then(() => notify("Booking reference copied."))
                .catch(() => notify(booking.reference))
            }
            aria-label="Copy booking reference"
          >
            <Copy size={17} />
          </button>
        </div>
        <Link
          to={`/tickets/${encodeURIComponent(booking.id)}`}
          className="text-link"
        >
          View receipt <ArrowRight size={16} />
        </Link>
      </div>
    </article>
  );
}

function TicketDetailsPage({
  id,
  identity,
}: {
  id: string;
  identity: Identity | null;
}) {
  const {
    data: booking,
    loading,
    error,
    reload,
  } = useData(
    () => request<Booking>(`/bookings/${encodeURIComponent(id)}`),
    [id],
  );
  if (!identity)
    return (
      <main className="wrap tickets-page" id="main">
        <Empty
          title="Sign in to view this receipt"
          detail="Booking receipts are available to the account that made the reservation."
          action={
            <Link
              className="button primary"
              to={`/login?next=${encodeURIComponent(`/tickets/${encodeURIComponent(id)}`)}`}
            >
              Sign in <ArrowRight size={16} />
            </Link>
          }
        />
      </main>
    );
  return (
    <main className="wrap tickets-page" id="main">
      <Link to="/tickets" className="back-link">
        <ArrowLeft size={16} /> My tickets
      </Link>
      {loading ? (
        <div className="page-loading">
          <Spinner /> Loading receipt
        </div>
      ) : error || !booking ? (
        <Notice tone="error">
          {error || "Receipt unavailable."}{" "}
          <button className="inline-button" onClick={reload}>
            Try again
          </button>
        </Notice>
      ) : (
        <div className="receipt-detail">
          <div className="success-mark">
            <Check size={25} />
          </div>
          <span className="eyebrow">Booking confirmed</span>
          <h1>{booking.eventName}</h1>
          <p>
            {fmt(booking.eventAt, { dateStyle: "full" })} ·{" "}
            {booking.location || "Location not set"}
          </p>
          <BookingCard booking={booking} notify={() => {}} />
        </div>
      )}
    </main>
  );
}

function ProfilePage({
  identity,
  loading,
  signOut,
}: {
  identity: Identity | null;
  loading: boolean;
  signOut: () => void;
}) {
  return (
    <main className="wrap profile-page" id="main">
      <div className="page-intro">
        <span className="eyebrow">Your account</span>
        <h1>Profile.</h1>
      </div>
      {loading ? (
        <div className="page-loading">
          <Spinner />
        </div>
      ) : identity ? (
        <section className="profile-card">
          <div className="avatar">
            <UserRound />
          </div>
          <div>
            <h2>{identity.email}</h2>
            <p className="meta">QueueGate participant</p>
          </div>
          <div className="profile-actions">
            <Link to="/tickets" className="profile-link">
              <Ticket /> My tickets <ArrowRight />
            </Link>
            {identity.role === "ORGANIZER" && (
              <Link to="/organizer" className="profile-link">
                <Grid2X2 /> Organizer console <ArrowRight />
              </Link>
            )}
            <button className="profile-link" onClick={signOut}>
              <LogOut /> Sign out <ArrowRight />
            </button>
          </div>
        </section>
      ) : (
        <Empty
          title="Sign in to your account"
          detail="Manage your bookings and get back to a reservation."
          action={
            <Link className="button primary" to="/login?next=%2Fprofile">
              Sign in <ArrowRight size={16} />
            </Link>
          }
        />
      )}
    </main>
  );
}

function OrganizerApp({
  loc,
  identity,
  loading,
  notify,
  signOut,
}: {
  loc: string;
  identity: Identity | null;
  loading: boolean;
  notify: (s: string) => void;
  signOut: () => Promise<void>;
}) {
  const [mobileNav, setMobileNav] = useState(false);
  if (loading)
    return (
      <div className="page-loading">
        <Spinner />
      </div>
    );
  if (!identity)
    return (
      <div className="organizer-auth">
        <Brand />
        <Empty
          title="Organizer sign in required"
          detail="Organizer access is assigned by QueueGate. Sign in with an authorized organizer account."
          action={
            <Link
              className="button primary"
              to={`/login?next=${encodeURIComponent(loc)}`}
            >
              Sign in <ArrowRight size={16} />
            </Link>
          }
        />
      </div>
    );
  if (identity.role !== "ORGANIZER")
    return (
      <div className="organizer-auth">
        <Brand />
        <Empty
          title="Organizer access required"
          detail="This account does not have access to the organizer workspace."
          action={
            <Link className="button secondary" to="/">
              Back to discovery
            </Link>
          }
        />
      </div>
    );
  const listRoute = loc === "/organizer/events";
  const activityRoute = loc === "/organizer/activity";
  const profileRoute = loc === "/organizer/profile";
  const isNew = loc === "/organizer/events/new";
  const editMatch = isNew ? null : loc.match(/^\/organizer\/events\/([^/]+)$/);
  const pageTitle = activityRoute
    ? "Activity"
    : profileRoute
      ? "Profile"
      : listRoute
        ? "Events"
        : isNew
          ? "Create event"
          : editMatch
            ? "Event settings"
            : "Overview";
  return (
    <div className="org-shell">
      <aside className={`org-sidebar ${mobileNav ? "open" : ""}`}>
        <Brand />
        <div className="workspace-badge">
          <span>Q</span>
          <div>
            <strong>Organizer</strong>
            <small>Workspace</small>
          </div>
          <ChevronDown size={15} />
        </div>
        <span className="nav-label">Workspace</span>
        <nav>
          {[
            ["/organizer", "Overview", Grid2X2],
            ["/organizer/events", "Events", CalendarDays],
            ["/organizer/activity", "Activity", Activity],
            ["/organizer/profile", "Profile", UserRound],
          ].map(([href, label, Icon]: any) => (
            <Link
              to={href}
              key={href}
              onClick={() => setMobileNav(false)}
              className={
                loc === href || (isNew && href === "/organizer/events")
                  ? "active"
                  : ""
              }
            >
              <Icon size={18} />
              {label}
            </Link>
          ))}
        </nav>
        <div className="org-side-bottom">
          <Link to="/" className="back-link">
            <ArrowLeft size={15} /> Participant view
          </Link>
          <span>QueueGate · Organizer</span>
        </div>
      </aside>
      <div className="org-main">
        <header className="org-topbar">
          <button
            className="icon-button org-menu"
            aria-label="Open navigation"
            onClick={() => setMobileNav(!mobileNav)}
          >
            <Menu />
          </button>
          <div className="breadcrumb">
            Workspace <span>/</span> {pageTitle}
          </div>
          <span className="org-identity">
            <span className="avatar-mini">
              {identity.email[0]?.toUpperCase()}
            </span>
            {identity.email}
          </span>
        </header>
        <main className="org-content" id="main">
          <OrganizerContent
            route={{ listRoute, activityRoute, profileRoute, editMatch, isNew }}
            notify={notify}
            identity={identity}
            signOut={signOut}
          />
        </main>
      </div>
    </div>
  );
}

type OrgRoute = {
  listRoute: boolean;
  activityRoute: boolean;
  profileRoute: boolean;
  editMatch: RegExpMatchArray | null;
  isNew: boolean;
};
function OrganizerContent({
  route,
  notify,
  identity,
  signOut,
}: {
  route: OrgRoute;
  notify: (s: string) => void;
  identity: Identity;
  signOut: () => Promise<void>;
}) {
  const [selected, setSelected] = useState("");
  const {
    data: events,
    loading,
    error,
    reload,
  } = useData(
    () => request<EventItem[]>("/organizer/events"),
    [route.listRoute],
  );
  const list = Array.isArray(events) ? events : [];
  useEffect(() => {
    if (!selected && list.length) setSelected(list[0].id);
  }, [list, selected]);
  const active = list.find((e) => e.id === selected) || list[0];
  if (route.isNew || route.editMatch)
    return (
      <EventEditor
        id={route.editMatch ? decodeURIComponent(route.editMatch[1]) : null}
        events={list}
        notify={notify}
      />
    );
  if (route.profileRoute)
    return (
      <>
        <div className="org-page-title">
          <div>
            <span className="eyebrow">Account</span>
            <h1>Profile</h1>
            <p>Organizer identity and workspace access.</p>
          </div>
        </div>
        <div className="org-panel org-profile">
          <div className="avatar">
            <UserRound />
          </div>
          <div className="org-profile-identity">
            <h2>{identity.email}</h2>
            <p className="meta">
              Organizer account · Access granted by QueueGate
            </p>
          </div>
          <Button variant="secondary" onClick={signOut}>
            Sign out <LogOut size={16} />
          </Button>
        </div>
      </>
    );
  if (route.listRoute)
    return (
      <OrgEvents
        events={list}
        loading={loading}
        error={error}
        reload={reload}
      />
    );
  if (route.activityRoute)
    return (
      <OrgActivity
        event={active}
        events={list}
        selected={selected}
        setSelected={setSelected}
        loading={loading}
        error={error}
        reload={reload}
      />
    );
  return (
    <OrgOverview
      events={list}
      selected={selected}
      setSelected={setSelected}
      active={active}
      loading={loading}
      error={error}
      reload={reload}
    />
  );
}

function OrgOverview({
  events,
  selected,
  setSelected,
  active,
  loading,
  error,
  reload,
}: {
  events: EventItem[];
  selected: string;
  setSelected: (s: string) => void;
  active?: EventItem;
  loading: boolean;
  error: string;
  reload: () => void;
}) {
  const [summary, setSummary] = useState<Summary | null>(null),
    [summaryError, setSummaryError] = useState(""),
    [last, setLast] = useState("");
  const load = useCallback(async () => {
    if (!active) return;
    try {
      const s = await request<Summary>(
        `/organizer/events/${encodeURIComponent(active.id)}/summary`,
      );
      setSummary(s);
      setSummaryError("");
      setLast(new Date().toLocaleTimeString());
    } catch (e) {
      setSummaryError(message(e));
    }
  }, [active?.id]);
  useEffect(() => {
    load();
  }, [load]);
  useEffect(() => {
    if (!active) return;
    const t = setInterval(load, 15000);
    return () => clearInterval(t);
  }, [load, active?.id]);
  const e = summary?.event || active;
  if (loading)
    return (
      <div className="page-loading">
        <Spinner />
      </div>
    );
  if (error)
    return (
      <Notice tone="error">
        {error}{" "}
        <button className="inline-button" onClick={reload}>
          Retry
        </button>
      </Notice>
    );
  if (!events.length)
    return (
      <div className="org-empty">
        <div className="org-page-title">
          <div>
            <span className="eyebrow">Organizer workspace</span>
            <h1>Overview</h1>
            <p>Manage events and monitor reservations.</p>
          </div>
          <Link to="/organizer/events/new" className="button primary">
            Create event <ArrowRight size={16} />
          </Link>
        </div>
        <Empty
          title="Create your first event"
          detail="Start with capacity, opening time and hold duration. Add event details for participants."
          action={
            <Link className="button primary" to="/organizer/events/new">
              Create event <ArrowRight size={16} />
            </Link>
          }
        />
      </div>
    );
  return (
    <>
      <div className="org-page-title">
        <div>
          <span className="eyebrow">Organizer workspace</span>
          <h1>Overview</h1>
          <p>Inventory and admission, at a glance.</p>
        </div>
        <div className="org-title-actions">
          <select
            aria-label="Select event"
            value={selected}
            onChange={(v) => setSelected(v.target.value)}
          >
            {events.map((v) => (
              <option key={v.id} value={v.id}>
                {v.name}
              </option>
            ))}
          </select>
          <Link to="/organizer/events/new" className="button primary">
            Create event <ArrowRight size={16} />
          </Link>
        </div>
      </div>
      {summaryError && (
        <Notice tone="warning">
          {summaryError} · Showing event details only.
        </Notice>
      )}
      <div className="org-event-banner">
        <Artwork name={e?.artwork} />
        <div>
          <span className={`state state-${e?.status.toLowerCase()}`}>
            {stateLabel(e!)}
          </span>
          <h2>{e?.name}</h2>
          <p>
            {fmt(e?.eventAt)} · {e?.location || "Location not set"}
          </p>
        </div>
        <Link
          to={`/organizer/events/${encodeURIComponent(e!.id)}`}
          className="icon-button"
          aria-label="Manage event"
        >
          <ArrowRight />
        </Link>
      </div>
      <div className="metric-grid">
        <Metric
          label="Capacity"
          value={e?.capacity ?? "—"}
          hint="Total inventory"
        />
        <Metric
          label="Confirmed"
          value={e?.bookedCount ?? "—"}
          hint="Bookings"
        />
        <Metric
          label="Active holds"
          value={e?.heldCount ?? "—"}
          hint="Reserved temporarily"
        />
        <Metric
          label="Waiting"
          value={summary?.queueAvailable ? (summary.waitingCount ?? "—") : "—"}
          hint={
            summary?.queueAvailable
              ? "Approximate queue"
              : "Queue projection unavailable"
          }
        />
      </div>
      <div className="org-dashboard-grid">
        <InventoryPanel event={e} />
        <section className="org-panel update-panel">
          <div className="panel-heading">
            <div>
              <h2>Operational status</h2>
              <p className="meta">Current event snapshot</p>
            </div>
            <button
              className="icon-button"
              onClick={load}
              aria-label="Refresh summary"
            >
              <Activity size={18} />
            </button>
          </div>
          <div className="operational-row">
            <span>Queue projection</span>
            <b
              className={summary?.queueAvailable ? "text-green" : "text-amber"}
            >
              {summary?.queueAvailable ? "Available" : "Unavailable"}
            </b>
          </div>
          <div className="operational-row">
            <span>Last updated</span>
            <b>{last || "—"}</b>
          </div>
          <div className="operational-row">
            <span>Event opening</span>
            <b>{fmt(e?.opensAt)}</b>
          </div>
          {summary?.recentActivity?.length ? (
            <div className="activity-list">
              <h3>Recent activity</h3>
              {summary.recentActivity.slice(0, 4).map((a, i) => (
                <div key={i}>
                  <span className="activity-dot" />
                  {activityLabel(a.type)}
                  <small>{a.occurredAt ? fmt(a.occurredAt) : ""}</small>
                </div>
              ))}
            </div>
          ) : null}
        </section>
      </div>
      <p className="data-note">
        Inventory totals come from the event summary. Queue count may be
        unavailable or approximate.
      </p>
    </>
  );
}
function Metric({
  label,
  value,
  hint,
}: {
  label: string;
  value: string | number;
  hint: string;
}) {
  return (
    <div className="metric-tile">
      <span>{label}</span>
      <strong>{value}</strong>
      <small>{hint}</small>
    </div>
  );
}
function activityLabel(type: string) {
  return type
    .replaceAll("_", " ")
    .replace(/\b\w/g, (letter) => letter.toUpperCase());
}
function InventoryPanel({ event }: { event?: EventItem }) {
  const capacity = event?.capacity ?? 0;
  const booked = event?.bookedCount ?? null;
  const held = event?.heldCount ?? null;
  const known = booked !== null && held !== null;
  const available =
    event?.available ??
    (booked !== null && held !== null
      ? Math.max(0, capacity - booked - held)
      : null);
  const used =
    booked !== null && held !== null && capacity
      ? Math.min(100, ((booked + held) / capacity) * 100)
      : null;
  return (
    <section className="org-panel inventory-panel">
      <div className="panel-heading">
        <div>
          <h2>Inventory</h2>
          <p className="meta">
            {capacity ? `${capacity} total tickets` : "Inventory not available"}
          </p>
        </div>
        <span className="availability-big">
          {available ?? "—"}
          <small>available</small>
        </span>
      </div>
      <div
        className="inventory-bar"
        aria-label={`Inventory breakdown ${known ? `${booked} booked, ${held} held, ${available ?? "unknown"} available` : "unavailable"}`}
      >
        <span
          className="booked"
          style={{
            width: `${booked !== null && capacity ? (booked / capacity) * 100 : 0}%`,
          }}
        />
        <span
          className="held"
          style={{
            width: `${held !== null && capacity ? (held / capacity) * 100 : 0}%`,
          }}
        />
      </div>
      <div className="inventory-legend">
        <span>
          <i className="booked-dot" /> Booked <b>{booked ?? "—"}</b>
        </span>
        <span>
          <i className="held-dot" /> Held <b>{held ?? "—"}</b>
        </span>
        <span>
          <i /> Available <b>{available ?? "—"}</b>
        </span>
      </div>
      <div className="inventory-foot">
        {used === null
          ? "Inventory breakdown unavailable"
          : `${Math.round(used)}% of capacity committed`}
      </div>
    </section>
  );
}

function OrgEvents({
  events,
  loading,
  error,
  reload,
}: {
  events: EventItem[];
  loading: boolean;
  error: string;
  reload: () => void;
}) {
  const [filter, setFilter] = useState("All"),
    [query, setQuery] = useState("");
  const filtered = events.filter(
    (e) =>
      (filter === "All" || e.status === filter.toUpperCase()) &&
      e.name.toLowerCase().includes(query.toLowerCase()),
  );
  return (
    <>
      <div className="org-page-title">
        <div>
          <span className="eyebrow">Workspace</span>
          <h1>Your events</h1>
          <p>Create, publish and manage reservations.</p>
        </div>
        <Link to="/organizer/events/new" className="button primary">
          Create event <ArrowRight size={16} />
        </Link>
      </div>
      <div className="org-toolbar">
        <div className="org-filters">
          {["All", "Open", "Scheduled", "Draft", "Closed"].map((t) => (
            <button
              key={t}
              className={filter === t ? "active" : ""}
              onClick={() => setFilter(t)}
            >
              {t}
            </button>
          ))}
        </div>
        <label className="org-search">
          <Search size={16} />
          <input
            placeholder="Search events"
            value={query}
            onChange={(e) => setQuery(e.target.value)}
          />
        </label>
      </div>
      {loading ? (
        <div className="page-loading">
          <Spinner />
        </div>
      ) : error ? (
        <Notice tone="error">
          {error}{" "}
          <button className="inline-button" onClick={reload}>
            Retry
          </button>
        </Notice>
      ) : filtered.length ? (
        <div className="events-table-wrap">
          <table className="events-table">
            <thead>
              <tr>
                <th>Event</th>
                <th>Status</th>
                <th>Confirmed</th>
                <th>Capacity</th>
                <th>Opens</th>
                <th />
              </tr>
            </thead>
            <tbody>
              {filtered.map((e) => (
                <tr key={e.id}>
                  <td>
                    <Link
                      to={`/organizer/events/${encodeURIComponent(e.id)}`}
                      className="table-event"
                    >
                      <Artwork name={e.artwork} />
                      <span>
                        <b>{e.name}</b>
                        <small>{e.location || "Location not set"}</small>
                      </span>
                    </Link>
                  </td>
                  <td>
                    <span className={`state state-${e.status.toLowerCase()}`}>
                      {stateLabel(e)}
                    </span>
                  </td>
                  <td>{e.bookedCount ?? "—"}</td>
                  <td>{e.capacity}</td>
                  <td>
                    {fmt(e.opensAt, {
                      dateStyle: "medium",
                      timeStyle: "short",
                    })}
                  </td>
                  <td>
                    <Link
                      className="icon-button"
                      to={`/organizer/events/${encodeURIComponent(e.id)}`}
                      aria-label={`Manage ${e.name}`}
                    >
                      <ArrowRight size={16} />
                    </Link>
                  </td>
                </tr>
              ))}
            </tbody>
          </table>
        </div>
      ) : (
        <Empty
          title={events.length ? "No matching events" : "No events yet"}
          detail={
            events.length
              ? "Try a different search or status filter."
              : "Create an event to begin managing reservations."
          }
          action={
            <Link className="button primary" to="/organizer/events/new">
              Create event <ArrowRight size={16} />
            </Link>
          }
        />
      )}
    </>
  );
}

function OrgActivity({
  event,
  events,
  selected,
  setSelected,
  loading,
  error,
  reload,
}: {
  event?: EventItem;
  events: EventItem[];
  selected: string;
  setSelected: (s: string) => void;
  loading: boolean;
  error: string;
  reload: () => void;
}) {
  const {
    data: summary,
    loading: sumLoading,
    error: sumError,
    reload: refresh,
  } = useData<Summary | null>(
    () =>
      event
        ? request<Summary>(
            `/organizer/events/${encodeURIComponent(event.id)}/summary`,
          )
        : Promise.resolve(null),
    [event?.id],
  );
  return (
    <>
      <div className="org-page-title">
        <div>
          <span className="eyebrow">Operational view</span>
          <h1>Activity</h1>
          <p>Event state supplied by the QueueGate service.</p>
        </div>
        {events.length > 0 && (
          <select
            value={selected}
            aria-label="Select event"
            onChange={(e) => setSelected(e.target.value)}
          >
            {events.map((e) => (
              <option key={e.id} value={e.id}>
                {e.name}
              </option>
            ))}
          </select>
        )}
      </div>
      {loading || sumLoading ? (
        <div className="page-loading">
          <Spinner />
        </div>
      ) : error || sumError ? (
        <Notice tone="error">
          {error || sumError}{" "}
          <button
            className="inline-button"
            onClick={() => {
              reload();
              refresh();
            }}
          >
            Try again
          </button>
        </Notice>
      ) : event ? (
        <>
          <div className="metric-grid">
            <Metric
              label="Bookings"
              value={event.bookedCount ?? "—"}
              hint="Authoritative event total"
            />
            <Metric
              label="Active holds"
              value={event.heldCount ?? "—"}
              hint="Temporary reservations"
            />
            <Metric
              label="Waiting"
              value={
                summary?.queueAvailable ? (summary.waitingCount ?? "—") : "—"
              }
              hint={
                summary?.queueAvailable
                  ? "Approximate queue"
                  : "Projection unavailable"
              }
            />
            <Metric
              label="Available"
              value={event.available ?? "—"}
              hint="Inventory snapshot"
            />
          </div>
          <section className="org-panel activity-status">
            <div className="panel-heading">
              <div>
                <h2>Recent operational status</h2>
                <p className="meta">Updates from the organizer summary</p>
              </div>
              <Button variant="secondary" onClick={refresh}>
                Refresh <Activity size={15} />
              </Button>
            </div>
            {summary?.recentActivity?.length ? (
              <div className="activity-list large">
                {summary.recentActivity.map((a, i) => (
                  <div key={i}>
                    <span className="activity-dot" />
                    <span>
                      {activityLabel(a.type)}
                      <small>{a.occurredAt ? fmt(a.occurredAt) : ""}</small>
                    </span>
                  </div>
                ))}
              </div>
            ) : (
              <p className="muted">
                The service has not supplied recent activity for this event.
              </p>
            )}
          </section>
          <InventoryPanel event={event} />
        </>
      ) : (
        <Empty
          title="Select an event"
          detail="Activity appears when you have an event in this workspace."
        />
      )}
    </>
  );
}

function EventEditor({
  id,
  events,
  notify,
}: {
  id: string | null;
  events: EventItem[];
  notify: (s: string) => void;
}) {
  const existing = events.find((e) => e.id === id);
  const {
    data: loaded,
    loading,
    error,
  } = useData(
    () =>
      id
        ? request<EventItem>(`/organizer/events/${encodeURIComponent(id)}`)
        : Promise.resolve(null),
    [id],
  );
  const event = loaded || existing;
  const locked = !!event && event.status !== "DRAFT";
  const [busy, setBusy] = useState(false),
    [err, setErr] = useState(""),
    [form, setForm] = useState({
      name: "",
      description: "",
      location: "",
      category: "",
      artwork: "afterhours",
      eventAt: "",
      opensAt: "",
      holdDurationSeconds: "300",
      capacity: "100",
    });
  const [showDialog, setShowDialog] = useState(false);
  useDialogAccessibility(showDialog, () => setShowDialog(false));
  useEffect(() => {
    if (event)
      setForm({
        name: event.name || "",
        description: event.description || "",
        location: event.location || "",
        category: event.category || "",
        artwork: event.artwork || "afterhours",
        eventAt: event.eventAt ? toLocal(event.eventAt) : "",
        opensAt: event.opensAt ? toLocal(event.opensAt) : "",
        holdDurationSeconds: String(event.holdDurationSeconds || 300),
        capacity: String(event.capacity || 100),
      });
  }, [event?.id]);
  function toLocal(v: string) {
    const d = new Date(v);
    return Number.isNaN(+d)
      ? ""
      : new Date(d.getTime() - d.getTimezoneOffset() * 60000)
          .toISOString()
          .slice(0, 16);
  }
  function update(key: keyof typeof form, value: string) {
    setForm((f) => ({ ...f, [key]: value }));
  }
  async function save(e: FormEvent) {
    e.preventDefault();
    setErr("");
    setBusy(true);
    const body = {
      ...form,
      capacity: Number(form.capacity),
      holdDurationSeconds: Number(form.holdDurationSeconds),
      eventAt: form.eventAt ? new Date(form.eventAt).toISOString() : null,
      opensAt: form.opensAt ? new Date(form.opensAt).toISOString() : null,
    };
    try {
      if (event)
        await request(`/events/${encodeURIComponent(event.id)}`, {
          method: "PATCH",
          body: JSON.stringify(body),
        });
      else
        await request("/events", {
          method: "POST",
          body: JSON.stringify(body),
        });
      notify("Draft saved.");
      go("/organizer/events");
    } catch (e) {
      setErr(message(e));
    } finally {
      setBusy(false);
    }
  }
  async function publish() {
    if (!event) return;
    setBusy(true);
    try {
      await request(`/events/${encodeURIComponent(event.id)}/publish`, {
        method: "POST",
      });
      notify("Event published.");
      go("/organizer/events");
    } catch (e) {
      setErr(message(e));
    } finally {
      setBusy(false);
      setShowDialog(false);
    }
  }
  async function closeEvent() {
    if (!event) return;
    setBusy(true);
    try {
      await request(`/events/${encodeURIComponent(event.id)}/close`, {
        method: "POST",
      });
      notify("Reservations closed.");
      go("/organizer/events");
    } catch (e) {
      setErr(message(e));
    } finally {
      setBusy(false);
      setShowDialog(false);
    }
  }
  if (loading)
    return (
      <div className="page-loading">
        <Spinner />
      </div>
    );
  if (error)
    return (
      <Notice tone="error">
        {error}{" "}
        <Link to="/organizer/events" className="text-link">
          Back to events
        </Link>
      </Notice>
    );
  const art = form.artwork;
  return (
    <>
      <div className="org-page-title">
        <div>
          <span className="eyebrow">
            {locked ? "Event settings" : "Event setup"}
          </span>
          <h1>{locked ? "Manage event" : "Create event"}</h1>
          <p>
            {locked
              ? "Published event settings are read only."
              : "Configure the experience and its reservation rules."}
          </p>
        </div>
        <Link to="/organizer/events" className="button secondary">
          <ArrowLeft size={16} /> Events
        </Link>
      </div>
      {err && <Notice tone="error">{err}</Notice>}
      <div className="editor-layout">
        <form className="org-panel editor-form" onSubmit={save}>
          <div className="editor-section">
            <div className="panel-heading">
              <div>
                <h2>Event details</h2>
                <p className="meta">Information participants will see.</p>
              </div>
              {event && (
                <span className={`state state-${event.status.toLowerCase()}`}>
                  {stateLabel(event)}
                </span>
              )}
            </div>
            <label className="field">
              Event name
              <input
                required
                maxLength={100}
                disabled={locked}
                value={form.name}
                onChange={(e) => update("name", e.target.value)}
                placeholder="e.g. Afterhours Festival"
              />
            </label>
            <label className="field">
              Description
              <textarea
                maxLength={1000}
                disabled={locked}
                value={form.description}
                onChange={(e) => update("description", e.target.value)}
                placeholder="What should people know about this event?"
              />
            </label>
            <div className="field-pair">
              <label className="field">
                Location
                <input
                  disabled={locked}
                  value={form.location}
                  onChange={(e) => update("location", e.target.value)}
                  placeholder="City or venue"
                />
              </label>
              <label className="field">
                Category
                <input
                  disabled={locked}
                  value={form.category}
                  onChange={(e) => update("category", e.target.value)}
                  placeholder="Music, festival, technology"
                />
              </label>
            </div>
            <label className="field">
              Event artwork
              <select
                disabled={locked}
                value={art}
                onChange={(e) => update("artwork", e.target.value)}
              >
                <option value="afterhours">Afterhours</option>
                <option value="spectrum">Spectrum</option>
                <option value="sunset">Sunset</option>
                <option value="future">Future</option>
              </select>
            </label>
          </div>
          <div className="editor-section">
            <div className="panel-heading">
              <div>
                <h2>Reservation settings</h2>
                <p className="meta">Capacity becomes fixed after publishing.</p>
              </div>
            </div>
            <div className="field-pair">
              <label className="field">
                Event date and time
                <input
                  type="datetime-local"
                  disabled={locked}
                  value={form.eventAt}
                  onChange={(e) => update("eventAt", e.target.value)}
                />
              </label>
              <label className="field">
                Reservations open
                <input
                  type="datetime-local"
                  required
                  disabled={locked}
                  value={form.opensAt}
                  onChange={(e) => update("opensAt", e.target.value)}
                />
                <small>
                  Times use your local timezone and are sent as an instant.
                </small>
              </label>
            </div>
            <div className="field-pair">
              <label className="field">
                Capacity
                <input
                  type="number"
                  min="1"
                  max="1000000"
                  required
                  disabled={locked}
                  value={form.capacity}
                  onChange={(e) => update("capacity", e.target.value)}
                />
              </label>
              <label className="field">
                Hold duration (seconds)
                <input
                  type="number"
                  min="30"
                  max="3600"
                  required
                  disabled={locked}
                  value={form.holdDurationSeconds}
                  onChange={(e) =>
                    update("holdDurationSeconds", e.target.value)
                  }
                />
              </label>
            </div>
          </div>
          <div className="editor-actions">
            {!locked && (
              <Button type="submit" variant="secondary" disabled={busy}>
                {busy ? <Spinner /> : "Save draft"}
              </Button>
            )}
            {event?.status === "DRAFT" && (
              <Button
                type="button"
                disabled={busy || !form.name || !form.opensAt || !form.capacity}
                onClick={() => setShowDialog(true)}
              >
                Publish event <ArrowRight size={16} />
              </Button>
            )}
            {event && ["OPEN", "SCHEDULED"].includes(event.status) && (
              <Button
                type="button"
                variant="danger"
                disabled={busy}
                onClick={() => setShowDialog(true)}
              >
                Close reservations
              </Button>
            )}
          </div>
        </form>
        <aside className="event-preview">
          <span className="eyebrow">Live preview</span>
          <div className="preview-card">
            <Artwork name={art} />
            <div className="preview-copy">
              <span className="state state-scheduled">
                {form.opensAt
                  ? `Opens ${fmt(new Date(form.opensAt).toISOString(), { dateStyle: "medium" })}`
                  : "Opening time"}
              </span>
              <h2>{form.name || "Your event name"}</h2>
              <p>
                {fmt(
                  form.eventAt ? new Date(form.eventAt).toISOString() : null,
                  { dateStyle: "medium" },
                )}{" "}
                · {form.location || "City or venue"}
              </p>
              <p>{form.category || "Category"}</p>
            </div>
          </div>
          <p className="fine-print">
            This preview reflects your current form. It does not publish the
            event.
          </p>
        </aside>
      </div>
      {showDialog && (
        <div
          className="modal-backdrop"
          onMouseDown={(event) => {
            if (event.target === event.currentTarget) setShowDialog(false);
          }}
        >
          <section
            className="dialog"
            role="dialog"
            aria-modal="true"
            aria-labelledby="publish-title"
          >
            <h2 id="publish-title">
              {event?.status === "DRAFT"
                ? "Publish this event?"
                : "Close reservations?"}
            </h2>
            <p>
              {event?.status === "DRAFT"
                ? "Capacity becomes immutable once published. Confirm the event details before continuing."
                : "New joins and admissions will stop. Existing holds follow the configured server policy."}
            </p>
            <div className="dialog-actions">
              <Button variant="secondary" onClick={() => setShowDialog(false)}>
                Review details
              </Button>
              <Button
                variant={event?.status === "DRAFT" ? "primary" : "danger"}
                disabled={busy}
                onClick={event?.status === "DRAFT" ? publish : closeEvent}
              >
                {busy ? (
                  <Spinner />
                ) : event?.status === "DRAFT" ? (
                  "Publish event"
                ) : (
                  "Close reservations"
                )}
              </Button>
            </div>
          </section>
        </div>
      )}
    </>
  );
}

createRoot(document.getElementById("root")!).render(
  <React.StrictMode>
    <App />
  </React.StrictMode>,
);
