package com.aksonocr.scan

import android.os.Bundle
import androidx.appcompat.app.AppCompatActivity
import com.aksonocr.scan.databinding.ActivityMainBinding
import com.aksonocr.scan.ui.CameraFragment
import com.aksonocr.scan.ui.ResultFragment

/**
 * Single activity host. Camera and result are two fragments so the camera screen keeps its
 * `PreviewView` lifecycle (and CameraX binding) when we navigate to the result screen.
 */
class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        if (savedInstanceState == null) {
            supportFragmentManager.beginTransaction()
                .replace(R.id.fragment_container, CameraFragment())
                .commit()
        }
    }

    fun showResult() {
        supportFragmentManager.beginTransaction()
            .replace(R.id.fragment_container, ResultFragment())
            .addToBackStack(BACK_STACK_RESULT)
            .commit()
    }

    fun backToCamera() {
        if (supportFragmentManager.backStackEntryCount > 0) {
            supportFragmentManager.popBackStack()
        }
    }

    private companion object {
        const val BACK_STACK_RESULT = "result"
    }
}
