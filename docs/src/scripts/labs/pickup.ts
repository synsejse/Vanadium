import { byId, selectButton } from './common';

const buttons = [...document.querySelectorAll<HTMLButtonElement>('[data-pause-pickup]')];
const space = byId<HTMLInputElement>('pickupSpace');
const dropped = Number(space.max);
const attempt = byId('pickupAttempt');
const resolution = byId('pickupResolution');
const planningAttempt = attempt.textContent;
const planningResolution = resolution.textContent;

/** Stop one publisher at each boundary. B can read through a claim but can only write an unclaimed head. */
function show(): void {
  const pause = buttons.find((button) => button.getAttribute('aria-pressed') === 'true')?.dataset.pausePickup;
  const capacity = space.valueAsNumber;
  const takenByA = pause === 'plan' ? 0 : capacity;
  const remaining = dropped - takenByA;
  byId('pickupSpaceLabel').textContent = capacity === 1 ? '1 item' : `${capacity} items`;

  switch (pause) {
    case 'plan':
      attempt.textContent = planningAttempt;
      resolution.textContent = planningResolution;
      break;
    case 'claim':
      attempt.textContent = 'B sees all five, but the drop is claimed. B queues a retry and frees the worker.';
      resolution.textContent = remaining
        ? 'A commits. B plans again from the smaller stack and takes the rest.'
        : 'A commits. B checks again and finds no drop.';
      break;
    case 'commit':
      attempt.textContent = remaining
        ? `B sees ${remaining} left. The claim still occupies the slot, so B queues a retry.`
        : 'B sees the empty drop. Confirming that result still needs a free slot.';
      resolution.textContent = remaining
        ? 'A releases the claim. B takes the remainder.'
        : 'A releases the claim. B confirms there is nothing to take.';
      break;
  }
  byId('pickupCounts').textContent = `A +${takenByA} · B +${remaining} · Ground 0`;
}

for (const button of buttons) {
  button.addEventListener('click', () => {
    selectButton(buttons, button);
    for (const other of buttons) other.setAttribute('aria-pressed', String(other === button));
    show();
  });
}
space.addEventListener('input', show);
show();
