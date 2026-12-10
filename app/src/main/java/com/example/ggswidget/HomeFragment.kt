package com.example.ggswidget

import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.Toast
import androidx.fragment.app.Fragment
import androidx.navigation.fragment.findNavController
import com.google.android.material.floatingactionbutton.FloatingActionButton

class HomeFragment : Fragment() {
    override fun onCreateView(
        inflater: LayoutInflater, container: ViewGroup?, savedInstanceState: Bundle?
    ): View = inflater.inflate(R.layout.fragment_home, container, false)

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        view.findViewById<FloatingActionButton>(R.id.fab_settings).setOnClickListener {
            findNavController().navigate(R.id.action_homeFragment_to_settingsFragment)
        }
        view.findViewById<Button>(R.id.reconnectButton).setOnClickListener {
            val context = requireContext()
            val message = when {
                WalltakerWebSocketService.configuredWidgetIds(context).isEmpty() -> R.string.connection_no_widgets
                WalltakerWebSocketService.start(context, forceReconnect = true) -> R.string.connection_reconnecting
                else -> R.string.connection_start_failed
            }
            Toast.makeText(context, message, Toast.LENGTH_SHORT).show()
        }
    }
}
