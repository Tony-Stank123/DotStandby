"""Starts the tray version of the deck. Importing deck (rather than running it) uses its
compiled copy in __pycache__, which starts faster and needs less memory."""
import sys

import deck

deck.tray(quiet="--quiet" in sys.argv, wait="--wait" in sys.argv)
