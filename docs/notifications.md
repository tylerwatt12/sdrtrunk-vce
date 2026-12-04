# Notifications

Open **Administration → Alerts → Notifications** to configure delivery. Alerts rules decide when an alert is created;
notification destinations decide where it goes. A topic can reach email, Pushover and subscribed browsers together.

## Set up delivery

1. Enable alerts and enter a recognizable VCE name in General. The optional VCE site address supplies links in
   notifications. Email and Pushover do not require your VCE installation to be publicly reachable.
2. Configure and save the delivery mechanism you want to use.
3. Add a named destination under Email or Pushover, select its topics, and save it.
4. Use **Send test** on that saved destination. This sends a real, clearly marked test message.
5. Create or edit rules on **Alerts**, choosing the topic each rule publishes to.

Each settings section has its own Save action. Saving does not send a test. Passwords and keys are not displayed
again: leave the replacement field blank to keep a saved value. Use the explicit clear control to remove a saved
connection credential. Settings and credentials are stored locally in the application's data folder; protect that
folder and your backups. The settings database is not an encrypted credential vault.

## Email (SMTP)

Configure the server, port, connection security, optional username/password and sender address. Use your provider's
SMTP credentials or app password. STARTTLS requires encryption; TLS uses an encrypted connection immediately.
Unencrypted connections are available for deliberately configured local relays. VCE does not silently downgrade TLS.

Each destination is one email address. A distribution-list address can reach a team. Messages contain the rule's
subject and plain text, with a VCE link when configured. VCE does not attach recordings or provide mail-account
OAuth sign-in, bounce processing or read receipts.

## Pushover

Install Pushover on the receiving devices. Register your own application in Pushover and save its application token
in VCE. Add a destination using a Pushover user or delivery-group key. Pushover manages group membership; VCE selects
which topics are sent to that group. User/group keys are kept private and can be replaced in the destination editor.

The initial connector sends ordinary notifications using the recipient's Pushover sound and quiet-hour settings.
A decoded radio emergency selects an alert rule; it does not automatically start Pushover's repeating emergency
alarm. Pushover acknowledgment tracking and manual alert rearming are separate features.

Pushover limits messages to 1,024 characters, so the phone text may be shorter than the saved alert. Its account
quota is shared across applications and group sends count for each member. VCE reports invalid credentials and
exhausted quota as failures rather than repeatedly submitting the same rejected request.

## Browser push

Direct browser push remains available. Configure the HTTPS address that recipients use to reach VCE, enable browser
push, then open **Topics** on each receiving device and subscribe. On iPhone/iPad, follow the existing Home Screen
installation instructions shown there. Browser notification permission and access to that HTTPS address are required.

VCE validates the configured address; there is no hosted public-access checker. Open it on the receiving device to
check actual reachability. Existing Direct subscriptions are preserved during the upgrade. Hosted RadioResolve
notification subscriptions are retired and must be replaced with a supported destination or Direct subscription.
RadioResolve call streaming is a separate feature.

## Topics, tests and delivery results

A topic's **Available to listeners** setting controls public browsing and browser subscription. Administrators can
route hidden topics to explicit email/Pushover destinations, including the hidden Administrator alerts topic for
receiver health. Pausing a topic stops new alerts while keeping its settings and history.

The rule Test action sends a marked alert to that topic's configured destinations and browser subscribers. It does
not consume normal repeat suppression. A destination test checks only the selected saved destination.

Accepted means that the receiving service accepted the message, not that a person saw or read it. Temporary failures
are retried with bounded delays while the alert remains current; normal unsent alerts expire after one hour.
Expired browser subscriptions require reconnecting from Topics. A timeout after a provider accepts a message can
lead to a duplicate on retry. Independent VCE installations also have independent repeat limits.

## Adding a connector

The delivery package defines a small NotificationConnector contract. A connector owns its typed connection and
recipient settings, message formatting and one send attempt. It returns accepted, retry, failed or destination-expired
with safe feedback. The shared delivery service owns queue scheduling, retry timing, expiry and status persistence.

Add the connector implementation and typed destination, register it with the delivery service, and add its settings
section using the shared form/action/modal components. Add focused local-provider tests for successful and failed
sends, routing and expiry. Keep provider responses, recipient material and credentials out of logs and public APIs.
No connector may perform network work on receiver decoding callbacks. A persisted destination-format change uses
the existing versioned Application Migrator; startup does not alter schemas.
